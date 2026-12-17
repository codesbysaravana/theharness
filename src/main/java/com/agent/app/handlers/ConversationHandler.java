package com.agent.app.handlers;

import com.agent.app.auth.AuthFilter;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.ConversationService;
import com.agent.app.conversations.Turn;
import com.agent.app.router.Router;
import com.agent.app.runs.RunStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

import java.util.List;
import java.util.NoSuchElementException;

/**
 * The read side of a conversation, and the one write that is not a turn: creating an empty one.
 *
 * A turn is still started by {@code POST /chat} with a {@code conversation_id}, so there is a single
 * path that runs a prompt. This handler only lists what is there, shows one conversation with its
 * turns in order, and opens a conversation the console can then type into.
 */
public class ConversationHandler {

    private final ConversationService conversations;
    private final ObjectMapper mapper = new ObjectMapper();

    public ConversationHandler(ConversationService conversations) {
        this.conversations = conversations;
    }

    /**
     * GET /conversations: newest activity first, the caller's own only, and at most {@code limit} of
     * them when the caller asks for a page. A page is what makes the read cheap: the store stops
     * reading once it has that many, instead of loading every conversation the harness ever wrote.
     */
    public void list(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String userId = callerUserId(ctx);
        Integer limit;
        try {
            limit = parseLimitParam(req);
        } catch (IllegalArgumentException e) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(e.getMessage()), keepAlive);
            return;
        }
        try {
            ArrayNode items = mapper.createArrayNode();
            for (ConversationRecord record : conversations.store().listRecent(userId, limit)) {
                items.add(summaryJson(record));
            }
            ObjectNode root = mapper.createObjectNode();
            root.set("conversations", items);
            sendJson(ctx, HttpResponseStatus.OK, mapper.writeValueAsString(root), keepAlive);
        } catch (Exception e) {
            sendJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, errorJson("Could not list conversations"), keepAlive);
        }
    }

    /** POST /conversations: an empty conversation, so the console knows its id before the first turn. */
    public void create(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String userId = callerUserId(ctx);
        String title = "";
        String raw = req.content().toString(CharsetUtil.UTF_8);
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode json = mapper.readTree(raw);
                title = json.path("title").asText("");
            } catch (Exception e) {
                sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson("Invalid JSON body"), keepAlive);
                return;
            }
        }
        try {
            ConversationRecord record = conversations.create(userId, title);
            sendJson(ctx, HttpResponseStatus.CREATED, mapper.writeValueAsString(summaryJson(record)), keepAlive);
        } catch (IllegalArgumentException e) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson(e.getMessage()), keepAlive);
        } catch (Exception e) {
            sendJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, errorJson("Could not create conversation"), keepAlive);
        }
    }

    /** GET /conversations/{id}: the conversation and every turn in the order it was asked. */
    public void get(ChannelHandlerContext ctx, FullHttpRequest req) {
        boolean keepAlive = HttpUtil.isKeepAlive(req);
        String conversationId = Router.pathParam(ctx, "id");
        if (conversationId == null || conversationId.isBlank()) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson("Missing conversation id"), keepAlive);
            return;
        }
        try {
            ConversationRecord record = conversations.require(conversationId, callerUserId(ctx));
            sendJson(ctx, HttpResponseStatus.OK, mapper.writeValueAsString(detailJson(record)), keepAlive);
        } catch (NoSuchElementException e) {
            sendJson(ctx, HttpResponseStatus.NOT_FOUND, errorJson("Conversation not found"), keepAlive);
        } catch (SecurityException e) {
            sendJson(ctx, HttpResponseStatus.FORBIDDEN, errorJson("Conversation belongs to another user"), keepAlive);
        } catch (IllegalArgumentException e) {
            sendJson(ctx, HttpResponseStatus.BAD_REQUEST, errorJson("Invalid conversation id"), keepAlive);
        } catch (Exception e) {
            sendJson(ctx, HttpResponseStatus.INTERNAL_SERVER_ERROR, errorJson("Could not read conversation"), keepAlive);
        }
    }

    private static Integer parseLimitParam(FullHttpRequest req) {
        List<String> values = new QueryStringDecoder(req.uri()).parameters().get("limit");
        if (values == null || values.isEmpty()) {
            return null;
        }
        String raw = values.get(0);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid 'limit' query parameter: " + raw);
        }
        if (parsed < 1) {
            throw new IllegalArgumentException("'limit' must be at least 1");
        }
        return parsed;
    }

    private ObjectNode summaryJson(ConversationRecord record) {
        ObjectNode node = mapper.createObjectNode();
        node.put("conversation_id", record.conversationId);
        node.put("title", record.title != null ? record.title : "");
        node.put("created_at", record.createdAt);
        node.put("updated_at", record.updatedAt);
        List<Turn> turns = record.turns != null ? record.turns : List.of();
        node.put("turn_count", turns.size());
        Turn last = turns.isEmpty() ? null : turns.get(turns.size() - 1);
        if (last != null) {
            node.put("last_status", last.status() != null ? last.status().name() : RunStatus.IN_PROGRESS.name());
            node.put("last_run_id", last.runId());
            node.put("last_prompt", last.prompt() != null ? last.prompt() : "");
        }
        return node;
    }

    private ObjectNode detailJson(ConversationRecord record) {
        ObjectNode node = summaryJson(record);
        ArrayNode turns = node.putArray("turns");
        if (record.turns != null) {
            for (Turn turn : record.turns) {
                ObjectNode item = turns.addObject();
                item.put("turn_id", turn.turnId());
                item.put("run_id", turn.runId());
                item.put("prompt", turn.prompt() != null ? turn.prompt() : "");
                item.put("status", turn.status() != null ? turn.status().name() : null);
                if (turn.response() != null) {
                    item.put("response", turn.response());
                }
                if (turn.error() != null) {
                    item.put("error", turn.error());
                }
                item.put("created_at", turn.createdAt());
                if (turn.endedAt() != null) {
                    item.put("ended_at", turn.endedAt());
                }
            }
        }
        return node;
    }

    private String callerUserId(ChannelHandlerContext ctx) {
        AuthPrincipal principal = ctx.channel().attr(AuthFilter.PRINCIPAL_ATTR).get();
        return principal != null ? principal.userId() : null;
    }

    private String errorJson(String message) {
        try {
            return mapper.writeValueAsString(mapper.createObjectNode().put("error", message));
        } catch (Exception e) {
            return "{\"error\":\"Unknown error\"}";
        }
    }

    private void sendJson(ChannelHandlerContext ctx, HttpResponseStatus status, String body, boolean keepAlive) {
        byte[] bytes = body.getBytes(CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(
                HttpVersion.HTTP_1_1,
                status,
                Unpooled.wrappedBuffer(bytes)
        );
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, HttpHeaderValues.APPLICATION_JSON);
        response.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, bytes.length);

        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            ctx.writeAndFlush(response);
        } else {
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }
    }
}
