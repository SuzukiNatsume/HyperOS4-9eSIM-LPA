package io.github.local.esimh4probe;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Runs the module scripts with root and tells apart why a run did not succeed. */
final class RootShell {
    static final String MODULE_DIR = "/data/adb/modules/XiaomiEsimLPAHyperOS4";

    private static final long TIMEOUT_S = 60L;

    enum Status {
        OK,
        /** The script ran and reported an error; see {@link Result#output}. */
        SCRIPT_FAILED,
        /** No answer in time. The script may still be running: killing su does not stop it. */
        TIMEOUT,
        /** There is no su, root was refused, or the module is not installed. */
        DENIED
    }

    static final class Result {
        final Status status;
        final String output;

        Result(Status status, String output) {
            this.status = status;
            this.output = output;
        }
    }

    private RootShell() {}

    /** Blocks until the command ends or times out, so call it on a worker thread. */
    static Result run(String command) {
        Process process;
        try {
            process = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
        } catch (IOException e) {
            return new Result(Status.DENIED, "");
        }
        // Read while the command runs: a full pipe would block it until the timeout.
        ByteArrayOutputStream collected = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> collect(process, collected), "EsimH4-RootOutput");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(TIMEOUT_S, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(Status.TIMEOUT, text(collected));
            }
            reader.join(2000L);
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            return new Result(Status.TIMEOUT, text(collected));
        }
        String output = text(collected);
        if (process.exitValue() == 0) return new Result(Status.OK, output);
        // The scripts print a RESULT line whenever they get as far as running.
        return new Result(output.contains("RESULT=") ? Status.SCRIPT_FAILED : Status.DENIED, output);
    }

    private static void collect(Process process, ByteArrayOutputStream out) {
        byte[] buffer = new byte[4096];
        try (InputStream in = process.getInputStream()) {
            int count;
            while ((count = in.read(buffer)) != -1) {
                synchronized (out) {
                    out.write(buffer, 0, count);
                }
            }
        } catch (IOException ignored) {
            // The process was killed after the timeout.
        }
    }

    private static String text(ByteArrayOutputStream out) {
        synchronized (out) {
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }
}
