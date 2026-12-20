package io.github.sukhmanaulakh18.streamcore.lab;

/** The run could not be completed (infrastructure or configuration problem), as opposed to failing an invariant. */
public class LabException extends RuntimeException {
    public LabException(String message) {
        super(message);
    }

    public LabException(String message, Throwable cause) {
        super(message, cause);
    }

    /** The experiment needs something that is not configured, for example Toxiproxy. Nothing was created. */
    public static final class Unavailable extends LabException {
        public Unavailable(String message) {
            super(message);
        }
    }

    /** The run was cancelled through its {@link CancellationToken}. Cleanup was done before this was thrown. */
    public static final class Cancelled extends LabException {
        public Cancelled() {
            super("Run cancelled");
        }
    }
}
