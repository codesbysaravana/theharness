package com.agent.app.runs;

import java.util.List;
import java.util.Optional;

public interface RunStore {

    interface RunLock extends AutoCloseable {
        @Override
        void close();
    }

    void save(RunRecord record);

    Optional<RunRecord> load(String runId);

    default List<RunRecord> listAll() {
        return List.of();
    }

    default RunLock acquireLock(String runId) {
        return () -> {};
    }
}
