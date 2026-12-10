package fxterm.pty4jffm;

import module java.base;
import static fxterm.pty4jffm.Check.*;

final class UnixChecks {
    private UnixChecks() {}

    static List<Checks.Body> all() {
        return List.of(UnixChecks::exitCode, Check::badProgram, UnixChecks::unicode, UnixChecks::controllingTerminal, UnixChecks::ctrlC,
                UnixChecks::jobControl, UnixChecks::resize, UnixChecks::longOutput, UnixChecks::largePaste, UnixChecks::endDuringWrite, UnixChecks::teardown, UnixChecks::leaks);
    }

    static PtyProcess bash() throws IOException { return start("bash", "--norc", "--noprofile", "-i"); }

    static void exitCode() throws Exception {
        var p = start("sh", "-c", "exit 42");
        drain(p);
        check("exit code 42", p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 42, "got " + (p.isAlive() ? "still running" : p.exitValue()));
    }

    static void unicode() throws Exception {
        var env = new HashMap<>(System.getenv());
        env.put("LANG", "C.UTF-8");
        var p = new PtyProcessBuilder(new String[]{"sh", "-c", "printf 'नमस्ते ✓ καλημέρα 日本\\n'"}).setEnvironment(env).start();
        var out = drain(p);
        p.waitFor(10, TimeUnit.SECONDS);
        check("unicode echo", await(out, "नमस्ते ✓ καλημέρα 日本", 3000), "output: " + out);
    }

    static void controllingTerminal() throws Exception {
        var p = bash();
        var out = drain(p);
        type(p, "echo ctty=$(ps -o tty= -p $$ | tr -d ' ') pgid=$(ps -o pgid= -p $$ | tr -d ' ') pid=$$\r");
        check("shell has the pty as controlling terminal", await(out, "ctty=pts/", 5000) || await(out, "ctty=ttys", 100), out.toString());
        var m = Pattern.compile("pgid=([0-9]+) pid=([0-9]+)").matcher(out);
        check("shell leads its own process group", m.find() && m.group(1).equals(m.group(2)), out.toString());
        type(p, "exit 7\r");
        check("typed exit 7", p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 7, "alive=" + p.isAlive());
    }

    static void ctrlC() throws Exception {
        var p = bash();
        var out = drain(p);
        type(p, "sleep 100; echo after=$?\r");
        Thread.sleep(500);
        type(p, "\u0003");
        Thread.sleep(500);
        type(p, "echo rc-was-$?\r");
        check("Ctrl+C interrupts sleep", await(out, "rc-was-", 5000) && (out.indexOf("after=130") >= 0 || out.indexOf("rc-was-130") >= 0), out.toString());
        type(p, "exit\r");
        p.waitFor(10, TimeUnit.SECONDS);
    }

    static void jobControl() throws Exception {
        var p = bash();
        var out = drain(p);
        type(p, "sleep 100\r");
        Thread.sleep(500);
        type(p, "\u001a");
        check("Ctrl+Z stops the job", await(out, "Stopped", 5000), out.toString());
        type(p, "kill %1; echo jobs-done\r");
        await(out, "jobs-done", 5000);
        type(p, "exit\r");
        p.waitFor(10, TimeUnit.SECONDS);
    }

    static void resize() throws Exception {
        var p = bash();
        var out = drain(p);
        p.setWinSize(new WinSize(97, 33));
        type(p, "echo size=$(stty size)\r");
        check("resize seen by shell", await(out, "size=33 97", 5000), out.toString());
        type(p, "exit 3\r");
        check("bash exit 3", p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 3, "");
    }

    static void longOutput() throws Exception {
        var p = start("sh", "-c", "seq 1 200000");
        var out = drain(p);
        var done = p.waitFor(60, TimeUnit.SECONDS);
        check("long output, 200000 lines", done && await(out, "\n200000", 5000), "done=" + done + " chars=" + out.length());
    }

    /** A paste far larger than the pty's queues, written in one call while the output is read: the write must return
     *  and cat's copy must come back whole, which needs the reader to drain while the writer is blocked in write(2).
     *  Echo is off because the kernel drops echo it cannot queue while the output is backed up. */
    static void largePaste() throws Exception {
        var p = start("sh", "-c", "stty -echo && echo paste-ready && exec cat");
        var out = drain(p);
        check("large paste: cat ready", await(out, "paste-ready", 5000), out.toString());
        var line = "x".repeat(70) + "\n";
        var lines = 256 * 1024 / line.length();
        var paste = line.repeat(lines) + "paste-end\n";
        var failure = new AtomicReference<Throwable>();
        var writer = Thread.ofPlatform().daemon().start(() -> {
            try { type(p, paste); } catch (Throwable e) { failure.set(e); }
        });
        writer.join(30_000);
        check("large paste: the write returns", !writer.isAlive() && failure.get() == null,
                writer.isAlive() ? "still blocked after 30 s, read " + out.length() + " chars" : "failed: " + failure.get());
        var expected = (long) lines * 70;
        check("large paste: output read whole", await(out, "paste-end", 10_000) && xs(out) == expected,
                "x read " + xs(out) + " of " + expected);
        p.destroyForcibly();
        p.waitFor(10, TimeUnit.SECONDS);
    }

    /** The child ends while a write is blocked in write(2): the reader must still reach the end. Linux may never wake
     *  that writer, so only the reader is checked, and the writer is left to its daemon thread. */
    static void endDuringWrite() throws Exception {
        var p = start("sh", "-c", "sleep 1");
        var ended = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try { p.getInputStream().readAllBytes(); } catch (IOException ignored) {}
            ended.countDown();
        });
        Thread.ofPlatform().daemon().start(() -> {
            try { type(p, ("x".repeat(70) + "\n").repeat(15_000)); } catch (IOException ignored) {}
        });
        check("child ends during a write: exits", p.waitFor(10, TimeUnit.SECONDS), "still running");
        check("child ends during a write: the reader reaches the end", ended.await(5, TimeUnit.SECONDS), "reader still blocked");
    }

    static long xs(StringBuffer sb) { return sb.chars().filter(c -> c == 'x').count(); }

    static void teardown() throws Exception {
        var p = bash();
        var out = drain(p);
        type(p, "sleep 300 & echo child=$!\r");
        await(out, "child=", 5000);
        Thread.sleep(200);
        var m = Pattern.compile("child=([0-9]+)").matcher(out);
        m.find();
        var child = Long.parseLong(m.group(1));
        p.destroy();
        check("destroy ends shell", p.waitFor(5, TimeUnit.SECONDS), "");
        Thread.sleep(500);
        check("background child gone after destroy", ProcessHandle.of(child).map(h -> !h.isAlive()).orElse(true), "pid " + child);
        check("signal exit code is 128+SIGHUP", p.exitValue() == 129, "got " + p.exitValue());
    }

    static void leaks() throws Exception {
        var before = fds();
        for (var i = 0; i < 50; i++) {
            var p = start("sh", "-c", "echo x");
            if (i % 2 == 0) drain(p);
            p.waitFor(10, TimeUnit.SECONDS);
        }
        Thread.sleep(4500);
        var after = fds();
        check("no fd leak over 50 shells, half never read", after - before < 5, "before=" + before + " after=" + after);
    }

    static long fds() throws IOException {
        try (var s = Files.list(Path.of(Files.isDirectory(Path.of("/proc/self/fd")) ? "/proc/self/fd" : "/dev/fd"))) { return s.count(); }
    }
}
