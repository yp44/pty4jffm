package fxterm.pty4jffm.win;

import module java.base;
import static fxterm.pty4jffm.win.kernel32.Kernel32.*;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/** Blocking streams over the two pipes of a pseudo console, through ReadFile and WriteFile. A pipe is closed once a
 *  close has been asked for, and by whichever call on it ends last if one is in progress: new calls on it are refused
 *  meanwhile, so no call can land on a reused handle. The output pipe's close is asked for by the reader at its end,
 *  or by {@link #closeOutputWhenIdle()} once nobody reads any more (a terminal widget stops reading when its tab
 *  closes); the input pipe's by {@link #closeInput()} when the console closes. This object's lock guards the closes
 *  only and is never held during a call: a writer blocked in WriteFile while the console is busy writing its own
 *  output must not keep the reader from draining that output, or neither would ever move. */
final class HandleStreams {
    final MemorySegment fromConsole, toConsole;
    boolean outputClosed, inputClosed, closingOutput, closingInput;
    int reads, writes;

    HandleStreams(MemorySegment fromConsole, MemorySegment toConsole) { this.fromConsole = fromConsole; this.toConsole = toConsole; }

    synchronized void closeOutputWhenIdle() { closingOutput = true; closeIfIdle(); }

    synchronized void closeInput() { closingInput = true; closeIfIdle(); }

    synchronized boolean beginRead() { if (closingOutput) return false; reads++; return true; }

    synchronized void endRead(boolean end) { reads--; if (end) closingOutput = true; closeIfIdle(); }

    synchronized boolean beginWrite() { if (closingInput) return false; writes++; return true; }

    synchronized void endWrite() { writes--; closeIfIdle(); }

    private void closeIfIdle() {
        if (closingOutput && reads == 0 && !outputClosed) { outputClosed = true; CloseHandle(fromConsole); }
        if (closingInput && writes == 0 && !inputClosed) { inputClosed = true; CloseHandle(toConsole); }
    }

    InputStream in() {
        return new InputStream() {
            final Arena arena = Arena.ofAuto();
            final MemorySegment buf = arena.allocate(64 * 1024), count = arena.allocate(JAVA_INT);
            boolean eof;

            @Override public int read() throws IOException {
                var one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override public synchronized int read(byte[] b, int off, int len) {
                Objects.checkFromIndexSize(off, len, b.length);
                if (eof) return -1;
                if (len == 0) return 0;
                if (!beginRead()) { eof = true; return -1; }
                var n = 0;
                try {
                    var ok = ReadFile(fromConsole, buf, (int) Math.min(len, buf.byteSize()), count, MemorySegment.NULL);
                    n = ok == 0 ? 0 : count.get(JAVA_INT, 0);
                } finally { endRead(n == 0); }
                if (n == 0) { eof = true; return -1; }
                MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, b, off, n);
                return n;
            }
        };
    }

    /** Writers are kept in turn by the stream's own lock, not by this object's. */
    OutputStream out() {
        return new OutputStream() {
            final Arena arena = Arena.ofAuto();
            final MemorySegment buf = arena.allocate(64 * 1024), count = arena.allocate(JAVA_INT);

            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

            @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
                Objects.checkFromIndexSize(off, len, b.length);
                while (len > 0) {
                    var n = (int) Math.min(len, buf.byteSize());
                    MemorySegment.copy(b, off, buf, ValueLayout.JAVA_BYTE, 0, n);
                    for (var done = 0; done < n; ) {
                        if (!beginWrite()) throw new IOException("the terminal is closed");
                        var ok = 0;
                        try { ok = WriteFile(toConsole, buf.asSlice(done), n - done, count, MemorySegment.NULL); }
                        finally { endWrite(); }
                        if (ok == 0) throw new IOException("the terminal's input pipe is closed");
                        done += count.get(JAVA_INT, 0);
                    }
                    off += n; len -= n;
                }
            }
        };
    }
}
