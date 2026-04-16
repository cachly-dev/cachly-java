package dev.cachly;

/**
 * Workflow checkpoint client for agent workflows (feature V).
 * Obtain via {@link CachlyClient#workflow()}.
 */
public class WorkflowClient {

    private final String url;

    public WorkflowClient(String url) {
        this.url = url;
    }

    // TODO: Implement save, listRuns, getRun, latest, deleteRun methods
    // For now, this is a placeholder to satisfy the compilation.
}

