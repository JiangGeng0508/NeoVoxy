package me.cortex.voxy.common.util;

/** Attempts every cleanup action, preserving the first failure and suppressing later ones. */
public final class ExceptionCleanup {
    private Throwable failure;

    public ExceptionCleanup(Throwable failure) {
        this.failure = failure;
    }

    public void run(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | Error failure) {
            if (this.failure == null) {
                this.failure = failure;
            } else if (this.failure != failure) {
                this.failure.addSuppressed(failure);
            }
        }
    }

    public void rethrow() {
        if (this.failure instanceof RuntimeException failure) throw failure;
        if (this.failure instanceof Error failure) throw failure;
        if (this.failure != null) throw new RuntimeException(this.failure);
    }
}
