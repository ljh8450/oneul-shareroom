package com.oneul.shareroom.auth;

import java.io.*;
import java.net.*;
import java.util.concurrent.atomic.LongAdder;
import javax.net.SocketFactory;

/** Only counters leave the loopback JDBC connection. No SQL or response content is retained. */
public final class CountingSockets extends SocketFactory {
    static final LongAdder sent = new LongAdder();
    static final LongAdder received = new LongAdder();

    @Override public Socket createSocket() {
        return new Socket() {
            @Override public void connect(SocketAddress endpoint, int timeout) throws IOException {
                if (!(endpoint instanceof InetSocketAddress ip) || ip.isUnresolved() || !ip.getAddress().isLoopbackAddress())
                    throw new IOException("Expected a local container");
                super.connect(endpoint, timeout);
            }
            @Override public OutputStream getOutputStream() throws IOException {
                return new FilterOutputStream(super.getOutputStream()) {
                    @Override public void write(int b) throws IOException { out.write(b); sent.increment(); }
                    @Override public void write(byte[] b, int off, int n) throws IOException {
                        out.write(b, off, n);
                        sent.add(n);
                    }
                };
            }
            @Override public InputStream getInputStream() throws IOException {
                return new FilterInputStream(super.getInputStream()) {
                    @Override public int read() throws IOException {
                        int b = in.read();
                        if (b >= 0) received.increment();
                        return b;
                    }
                    @Override public int read(byte[] b, int off, int len) throws IOException {
                        int n = in.read(b, off, len);
                        if (n > 0) received.add(n);
                        return n;
                    }
                };
            }
        };
    }
    @Override public Socket createSocket(String h,int p) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(InetAddress h,int p) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(String h,int p,InetAddress a,int port) { throw new UnsupportedOperationException(); }
    @Override public Socket createSocket(InetAddress h,int p,InetAddress a,int port) { throw new UnsupportedOperationException(); }
}
