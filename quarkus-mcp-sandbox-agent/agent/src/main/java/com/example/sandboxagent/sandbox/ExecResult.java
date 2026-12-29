package com.example.sandboxagent.sandbox;

/**
 * What one command printed and how it ended. {@code notice} carries something the model must know
 * that is not part of the output, such as "this is a new sandbox".
 */
public record ExecResult(String stdout, String stderr, int exitCode, long durationMs, boolean timedOut, String notice) {

    /** Renders the result the way a model reads it best, clipped so one noisy run cannot fill its context. */
    public String forModel(int maxChars) {
        StringBuilder sb = new StringBuilder();
        if (notice != null) {
            sb.append("note: ").append(notice).append('\n');
        }
        if (timedOut) {
            sb.append("The command ran too long and was killed.\n");
        }
        sb.append("exit_code: ").append(exitCode).append('\n');
        if (!stdout.isEmpty()) {
            sb.append("stdout:\n").append(clip(stdout, maxChars)).append('\n');
        }
        if (!stderr.isEmpty()) {
            sb.append("stderr:\n").append(clip(stderr, maxChars)).append('\n');
        }
        if (stdout.isEmpty() && stderr.isEmpty()) {
            sb.append("(no output)\n");
        }
        return sb.toString();
    }

    /** Keeps the start and the end. The end of a stack trace is the part that names the error. */
    static String clip(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int head = max / 2;
        int tail = max - head;
        return text.substring(0, head)
                + "\n... [" + (text.length() - max) + " characters not shown] ...\n"
                + text.substring(text.length() - tail);
    }
}
