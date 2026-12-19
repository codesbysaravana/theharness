package com.agent.app.workspace;

import com.agent.app.runs.RunRecord;

import java.nio.file.Path;

/**
 * Remote durable snapshot sync for run/conversation workspaces across harness boxes.
 *
 * Local tools and Docker sandboxes always operate on fast local disk; this store hydrates a
 * cold box from a single immutable archive and checkpoints updated snapshots under fencing-token
 * protection so paused stale workers cannot clobber newer workspace state.
 */
public interface WorkspaceSnapshotStore extends AutoCloseable {

    record Scope(String runId, String id, boolean conversation) {
        public static Scope forRun(RunRecord record) {
            if (record.conversationId != null && !record.conversationId.isBlank()) {
                return new Scope(record.runId, record.conversationId, true);
            }
            return new Scope(record.runId, record.runId, false);
        }
    }

    /** Ensures {@code localWorkspaceDir} matches the latest committed remote snapshot, if any. */
    void hydrate(Scope scope, Path localWorkspaceDir);

    /**
     * Archives {@code localWorkspaceDir} to an immutable remote object key and commits that key
     * under {@code fencingToken}.
     */
    void checkpoint(Scope scope, Path localWorkspaceDir, long fencingToken);

    @Override
    default void close() {}
}
