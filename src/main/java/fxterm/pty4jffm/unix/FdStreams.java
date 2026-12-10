package fxterm.pty4jffm.unix;

import module java.base;

/** Blocking streams over the pty master. The fd is closed once a close has been asked for, by the reader at its end
 *  or after the process has ended by {@link #closeWhenIdle()} when nobody reads any more (a terminal widget stops
 *  reading when its tab closes), and by whichever call ends last if one is in progress: new calls are refused
 *  meanwhile, so no read or write can land on a reused fd number. This object's lock guards the close only and is
 *  never held during a read or a write: a writer blocked in write(2) while the pty's input queue is full must not
 *  keep the reader from draining the output the child is waiting to write, or neither would ever move. A write that
 *  never returns (Linux does not always wake a writer when the child goes) keeps the fd open. */
final class FdStreams {
    final Posix posix;
    final int fd;
    boolean closed, closing;
    int calls;

    FdStreams(Posix posix, int fd) { this.posix = posix; this.fd = fd; }

    synchronized void closeWhenIdle() { closing = true; closeIfIdle(); }

    /** Before a read or a write: false once the fd is closed or about to be. */
    synchronized boolean begin() { if (closing) return false; calls++; return true; }

    /** After a read or a write; {@code last} asks for the close, as the reader does at the end. */
    synchronized void end(boolean last) { calls--; if (last) closing = true; closeIfIdle(); }

    private void closeIfIdle() { if (closing && calls == 0 && !closed) { closed = true; posix.close(fd); } }

    InputStream in() {
        return new InputStream() {
            final MemorySegment buf = Arena.ofAuto().allocate(64 * 1024);
            boolean eof;

            @Override public int read() throws IOException {
                var one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override public synchronized int read(byte[] b, int off, int len) {
                Objects.checkFromIndexSize(off, len, b.length);
                if (eof) return -1;
                if (len == 0) return 0;
                if (!begin()) { eof = true; return -1; }
                var n = -1;
                try { n = (int) posix.read(fd, buf, Math.min(len, buf.byteSize())); }
                finally { end(n <= 0); }
                if (n <= 0) { eof = true; return -1; }
                MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, b, off, n);
                return n;
            }
        };
    }

    /** Writers are kept in turn by the stream's own lock, not by this object's. */
    OutputStream out() {
        return new OutputStream() {
            final MemorySegment buf = Arena.ofAuto().allocate(64 * 1024);

            @Override public void write(int b) throws IOException { write(new byte[]{(byte) b}, 0, 1); }

            @Override public synchronized void write(byte[] b, int off, int len) throws IOException {
                Objects.checkFromIndexSize(off, len, b.length);
                while (len > 0) {
                    var n = (int) Math.min(len, buf.byteSize());
                    MemorySegment.copy(b, off, buf, ValueLayout.JAVA_BYTE, 0, n);
                    for (var done = 0; done < n; ) {
                        if (!begin()) throw new IOException("the terminal is closed");
                        var w = -1L;
                        try { w = posix.write(fd, buf.asSlice(done), n - done); }
                        finally { end(false); }
                        if (w <= 0) throw new IOException("write to the terminal failed");
                        done += (int) w;
                    }
                    off += n; len -= n;
                }
            }
        };
    }
}
