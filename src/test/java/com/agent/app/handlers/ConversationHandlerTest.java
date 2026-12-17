package com.agent.app.handlers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.agent.app.auth.AuthFilter;
import com.agent.app.auth.AuthVerifier.AuthPrincipal;
import com.agent.app.conversations.ConversationRecord;
import com.agent.app.conversations.ConversationService;
import com.agent.app.conversations.InMemoryConversationStore;
import com.agent.app.conversations.Turn;
import com.agent.app.router.DispatcherHandler;
import com.agent.app.router.Router;
import com.agent.app.runs.RunStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.CharsetUtil;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class ConversationHandlerTest {

    private final ObjectMapper mapper = new ObjectMapper();

    private Router router(ConversationService service) {
        ConversationHandler handler = new ConversationHandler(service);
        Router router = new Router();
        router.addRoute(HttpMethod.GET, "/conversations", handler::list);
        router.addRoute(HttpMethod.POST, "/conversations", handler::create);
        router.addRoute(HttpMethod.GET, "/conversations/{id}", handler::get);
        return router;
    }

    private FullHttpResponse dispatch(
            ConversationService service,
            HttpMethod method,
            String path,
            String body,
            String userId
    ) {
        EmbeddedChannel channel = new EmbeddedChannel(new DispatcherHandler(router(service)));
        if (userId != null) {
            channel.attr(AuthFilter.PRINCIPAL_ATTR).set(new AuthPrincipal(userId, "sid-1", userId + "@test"));
        }
        FullHttpRequest req = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                method,
                path,
                Unpooled.copiedBuffer(body, CharsetUtil.UTF_8)
        );
        channel.writeInbound(req);
        channel.runPendingTasks();
        return channel.readOutbound();
    }

    @Test
    void createReturnsAnEmptyConversationWithItsId() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());

        FullHttpResponse res = dispatch(service, HttpMethod.POST, "/conversations",
                "{\"title\":\"make the tests pass\"}", "user-1");
        try {
            assertEquals(HttpResponseStatus.CREATED, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertFalse(json.path("conversation_id").asText().isBlank());
            assertEquals("make the tests pass", json.path("title").asText());
            assertEquals(0, json.path("turn_count").asInt());
            assertTrue(service.store().load(json.path("conversation_id").asText()).isPresent());
        } finally {
            res.release();
        }
    }

    @Test
    void listShowsOnlyTheCallersConversationsNewestFirst() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());
        ConversationRecord mine = service.create("user-1", "first question");
        ConversationRecord other = service.create("user-2", "not mine");
        ConversationRecord newer = service.create("user-1", "second question");
        // Same-millisecond creates would tie on updatedAt; give the newer one a later stamp so the
        // order this asserts is the order the store reports, not the order the clock happened to give.
        newer.updatedAt = mine.updatedAt + 1_000L;
        service.store().save(newer);

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/conversations", "", "user-1");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode items = mapper.readTree(res.content().toString(CharsetUtil.UTF_8)).path("conversations");
            assertEquals(2, items.size());
            List<String> ids = new ArrayList<>();
            items.forEach(item -> ids.add(item.path("conversation_id").asText()));
            assertTrue(ids.contains(mine.conversationId));
            assertTrue(ids.contains(newer.conversationId));
            assertFalse(ids.contains(other.conversationId));
            assertEquals(newer.conversationId, ids.get(0));
        } finally {
            res.release();
        }
    }

    @Test
    void getReturnsEveryTurnInOrderWithItsRunAndAnswer() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());
        ConversationRecord record = service.create("user-1", "count to two");

        Turn first = service.startTurn(record.conversationId, "run-1", "count to two");
        service.finishTurn(record.conversationId, first.turnId(), RunStatus.COMPLETED, "one, two", null);
        Turn second = service.startTurn(record.conversationId, "run-2", "and to three");
        service.finishTurn(record.conversationId, second.turnId(), RunStatus.COMPLETED, "three", null);

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/conversations/" + record.conversationId, "", "user-1");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode json = mapper.readTree(res.content().toString(CharsetUtil.UTF_8));
            assertEquals(record.conversationId, json.path("conversation_id").asText());
            assertEquals(2, json.path("turn_count").asInt());
            JsonNode turns = json.path("turns");
            assertEquals(2, turns.size());
            assertEquals("run-1", turns.get(0).path("run_id").asText());
            assertEquals("count to two", turns.get(0).path("prompt").asText());
            assertEquals("one, two", turns.get(0).path("response").asText());
            assertEquals("COMPLETED", turns.get(0).path("status").asText());
            assertEquals("run-2", turns.get(1).path("run_id").asText());
            assertEquals("three", turns.get(1).path("response").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void getKeepsARunningTurnVisibleWithoutAnAnswer() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());
        ConversationRecord record = service.create("user-1", "long one");
        service.startTurn(record.conversationId, "run-1", "long one");

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/conversations/" + record.conversationId, "", "user-1");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode turn = mapper.readTree(res.content().toString(CharsetUtil.UTF_8)).path("turns").get(0);
            assertEquals("IN_PROGRESS", turn.path("status").asText());
            assertTrue(turn.path("response").isMissingNode());
        } finally {
            res.release();
        }
    }

    @Test
    void getRefusesAnotherUsersConversationAndMissingIds() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());
        ConversationRecord record = service.create("user-2", "private");

        FullHttpResponse forbidden = dispatch(
                service, HttpMethod.GET, "/conversations/" + record.conversationId, "", "user-1");
        try {
            assertEquals(HttpResponseStatus.FORBIDDEN, forbidden.status());
        } finally {
            forbidden.release();
        }

        FullHttpResponse missing = dispatch(service, HttpMethod.GET, "/conversations/does-not-exist", "", "user-1");
        try {
            assertEquals(HttpResponseStatus.NOT_FOUND, missing.status());
        } finally {
            missing.release();
        }

        FullHttpResponse invalid = dispatch(service, HttpMethod.GET, "/conversations/bad$id", "", "user-1");
        try {
            assertEquals(HttpResponseStatus.BAD_REQUEST, invalid.status());
        } finally {
            invalid.release();
        }
    }

    @Test
    void listStopsAtThePageSizeItWasAskedFor() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());
        ConversationRecord oldest = service.create("user-1", "first");
        ConversationRecord middle = service.create("user-1", "second");
        ConversationRecord newest = service.create("user-1", "third");
        oldest.updatedAt = 1_000L;
        middle.updatedAt = 2_000L;
        newest.updatedAt = 3_000L;
        service.store().save(oldest);
        service.store().save(middle);
        service.store().save(newest);

        FullHttpResponse res = dispatch(service, HttpMethod.GET, "/conversations?limit=2", "", "user-1");
        try {
            assertEquals(HttpResponseStatus.OK, res.status());
            JsonNode items = mapper.readTree(res.content().toString(CharsetUtil.UTF_8)).path("conversations");
            assertEquals(2, items.size());
            assertEquals(newest.conversationId, items.get(0).path("conversation_id").asText());
            assertEquals(middle.conversationId, items.get(1).path("conversation_id").asText());
        } finally {
            res.release();
        }
    }

    @Test
    void listRefusesAPageSizeThatIsNotAPositiveNumber() throws Exception {
        ConversationService service = new ConversationService(new InMemoryConversationStore());

        FullHttpResponse zero = dispatch(service, HttpMethod.GET, "/conversations?limit=0", "", "user-1");
        try {
            assertEquals(HttpResponseStatus.BAD_REQUEST, zero.status());
        } finally {
            zero.release();
        }

        FullHttpResponse word = dispatch(service, HttpMethod.GET, "/conversations?limit=all", "", "user-1");
        try {
            assertEquals(HttpResponseStatus.BAD_REQUEST, word.status());
        } finally {
            word.release();
        }
    }
}
