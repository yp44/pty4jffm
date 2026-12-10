package fxterm.pty4jffm.unix;

import module java.base;
import fxterm.pty4jffm.*;

/** A process in its own session on a pty. Ending it hangs up its whole process group, as closing a terminal does. */
public final class UnixPtyProcess extends PtyProcess {
    final Posix posix;
    final int pid, master;
    final FdStreams fds;
    final InputStream in;
    final OutputStream out;
    final CompletableFuture<Integer> exit = new CompletableFuture<>();
    volatile WinSize size;

    UnixPtyProcess(Posix posix, int pid, int master, WinSize size) {
        this.posix = posix; this.pid = pid; this.master = master; this.size = size;
        fds = new FdStreams(posix, master);
        in = fds.in();
        out = fds.out();
        Thread.ofPlatform().daemon().name("pty4jffm-wait-" + pid).start(this::watch);
    }

    /** After the exit, a reader still draining gets three seconds to reach the end itself; then an abandoned fd is closed,
     *  as soon as no read or write is in progress. */
    void watch() {
        exit.complete(exitCode(posix.waitpid(pid)));
        try { Thread.sleep(3_000); } catch (InterruptedException ignored) {}
        fds.closeWhenIdle();
    }

    public static UnixPtyProcess start(Posix posix, List<String> argv, Map<String, String> env, String dir, WinSize size) throws IOException {
        var master = posix.openMaster();
        try {
            posix.setWinSize(master, size.columns(), size.rows());
            var pid = posix.spawn(argv, env, dir, posix.slaveName(master), master);
            return new UnixPtyProcess(posix, pid, master, size);
        } catch (IOException | RuntimeException e) {
            posix.close(master);
            throw e;
        }
    }

    /** The shell's convention: the exit status, or 128 plus the signal that ended it. */
    static int exitCode(int status) {
        if (status == -1) return -1;
        return (status & 0x7f) == 0 ? (status >> 8) & 0xff : 128 + (status & 0x7f);
    }

    @Override public OutputStream getOutputStream() { return out; }
    @Override public InputStream getInputStream() { return in; }
    @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }
    @Override public long pid() { return pid; }
    @Override public boolean isAlive() { return !exit.isDone(); }
    @Override public CompletableFuture<Process> onExit() { return exit.thenApply(c -> this); }

    @Override public int waitFor() throws InterruptedException {
        try { return exit.get(); } catch (ExecutionException e) { throw new IllegalStateException(e.getCause()); }
    }

    @Override public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
        try { exit.get(timeout, unit); return true; }
        catch (TimeoutException e) { return false; }
        catch (ExecutionException e) { throw new IllegalStateException(e.getCause()); }
    }

    @Override public int exitValue() {
        if (!exit.isDone()) throw new IllegalThreadStateException("process " + pid + " has not exited");
        return exit.join();
    }

    /** SIGHUP to the session's process group; whatever is left after two seconds gets SIGKILL. */
    @Override public void destroy() {
        if (!isAlive()) return;
        posix.kill(-pid, posix.sighup());
        Thread.ofPlatform().daemon().start(() -> {
            try { if (!waitFor(2, TimeUnit.SECONDS)) destroyForcibly(); } catch (InterruptedException ignored) {}
        });
    }

    @Override public Process destroyForcibly() {
        if (isAlive()) posix.kill(-pid, posix.sigkill());
        return this;
    }

    @Override public void setWinSize(WinSize s) {
        synchronized (fds) { if (fds.closed) return; posix.setWinSize(master, s.columns(), s.rows()); }
        size = s;
    }

    @Override public WinSize getWinSize() { return size; }
}
