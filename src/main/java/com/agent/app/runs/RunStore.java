package com.agent.app.runs;

import java.util.Optional;

public interface RunStore {
    void save(RunRecord record);
    Optional<RunRecord> load(String runId);
}
