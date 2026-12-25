package com.oneul.shareroom.monitoring;

import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;

import javax.net.SocketFactory;

/** pgJDBC connects this socket itself and layers its normal TLS socket on top. */
public final class PostgresSockets extends SocketFactory {
    @Override
    public Socket createSocket() {
        DbWire.sockets.increment();
        return new Socket() {
            @Override
            public InputStream getInputStream() throws IOException {
                return new FilterInputStream(super.getInputStream()) {
                    @Override public int read() throws IOException {
                        int b = in.read();
                        if (b >= 0) DbWire.current().received.increment();
                        return b;
                    }

                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        int n = in.read(b, off, len);
                        if (n > 0) DbWire.current().received.add(n);
                        return n;
                    }

                    @Override public long skip(long n) throws IOException {
                        long skipped = in.skip(n);
                        if (skipped > 0) DbWire.current().received.add(skipped);
                        return skipped;
                    }
                };
            }

            @Override
            public OutputStream getOutputStream() throws IOException {
                return new FilterOutputStream(super.getOutputStream()) {
                    @Override public void write(int b) throws IOException {
                        out.write(b);
                        DbWire.current().sent.increment();
                    }

                    @Override public void write(byte[] b, int off, int len) throws IOException {
                        out.write(b, off, len);
                        DbWire.current().sent.add(len);
                    }
                };
            }
        };
    }

    // Only the unconnected entry point is used by pgJDBC.
    @Override public Socket createSocket(String h, int p) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(InetAddress h, int p) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(String h, int p, InetAddress a, int port) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(InetAddress h, int p, InetAddress a, int port) { throw new UnsupportedOperationException(); }
}
