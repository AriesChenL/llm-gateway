package com.lynn.gateway.upstream;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import javax.net.SocketFactory;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import okhttp3.Authenticator;
import okhttp3.ConnectionPool;
import okhttp3.Credentials;
import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Response;

/**
 * 统一的出站代理适配工具：为 OkHttp（及基于 OkHttp 的各厂商官方 SDK）统一接入
 * {@code http://}、{@code https://}、{@code socks5://}、{@code socks5h://} 代理及认证凭据。
 *
 * <ul>
 *   <li>{@code http://}：标准 {@link Proxy.Type#HTTP} + {@code Proxy-Authorization: Basic} 认证器</li>
 *   <li>{@code https://}：在连接到代理服务器时先建立 TLS（启用 SNI 与主机名校验），再走标准 HTTP 代理/CONNECT 隧道</li>
 *   <li>{@code socks5://} / {@code socks5h://}：独立 RFC 1928 + RFC 1929 SOCKS5 {@link SocketFactory}，
 *       每渠道独立携带凭据，不污染 JVM 全局 {@link java.net.Authenticator}；{@code socks5h://} 跳过本地 DNS 并将域名交由代理解析</li>
 * </ul>
 */
public final class ProxySupport {

    /** 供 socks5h:// 使用的占位 DNS：不发起本地 DNS 解析，保留原始域名供 SOCKS5h 代理解析。 */
    private static final Dns REMOTE_SOCKS_DNS = hostname -> {
        try {
            return List.of(InetAddress.getByAddress(hostname, new byte[] {127, 0, 0, 1}));
        } catch (UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    };

    private ProxySupport() {}

    /**
     * 将代理配置应用到 {@link OkHttpClient.Builder}。{@code proxy == null} 时保持直连默认行为，零额外开销。
     */
    public static void applyProxy(OkHttpClient.Builder builder, ProxyConfig proxy) {
        if (proxy == null) {
            return;
        }
        switch (proxy.scheme()) {
            case HTTP -> {
                builder.proxy(proxy.toJavaProxy());
                if (proxy.hasCredentials()) {
                    builder.proxyAuthenticator(basicProxyAuthenticator(proxy));
                }
            }
            case HTTPS -> {
                SSLSocketFactory sslFactory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                builder.proxy(proxy.toJavaProxy());
                builder.socketFactory(new TlsProxySocketFactory(proxy.host(), proxy.port(), sslFactory));
                if (proxy.hasCredentials()) {
                    builder.proxyAuthenticator(basicProxyAuthenticator(proxy));
                }
            }
            case SOCKS5 -> {
                // 使用独立 SocketFactory 实现每渠道隔离的 SOCKS5（含 RFC 1929 认证），避免 JVM 全局 Authenticator 串扰
                builder.proxy(Proxy.NO_PROXY);
                builder.socketFactory(new Socks5SocketFactory(proxy));
            }
            case SOCKS5H -> {
                builder.proxy(Proxy.NO_PROXY);
                builder.dns(REMOTE_SOCKS_DNS);
                builder.socketFactory(new Socks5SocketFactory(proxy));
            }
        }
    }

    /** 构建独立连接池的 {@link OkHttpClient}（适用于各官方 SDK 的代理通道）。 */
    public static OkHttpClient newOkHttpClient(ProxyConfig proxy, Duration connectTimeout,
                                               Duration readTimeout, Duration writeTimeout,
                                               boolean retryOnConnectionFailure) {
        OkHttpClient.Builder builder = new OkHttpClient.Builder()
                .retryOnConnectionFailure(retryOnConnectionFailure)
                .connectTimeout(connectTimeout)
                .readTimeout(readTimeout)
                .writeTimeout(writeTimeout)
                .callTimeout(Duration.ZERO)
                .connectionPool(new ConnectionPool());
        applyProxy(builder, proxy);
        return builder.build();
    }

    /** 构造标准 HTTP Basic 代理认证器，并防 407 死循环。 */
    public static Authenticator basicProxyAuthenticator(ProxyConfig proxy) {
        String credential = Credentials.basic(
                proxy.username(),
                proxy.password() == null ? "" : proxy.password(),
                StandardCharsets.UTF_8);
        return (_, response) -> {
            if (credential.equals(response.request().header("Proxy-Authorization"))) {
                return null;
            }
            if (priorResponseCount(response) >= 3) {
                return null;
            }
            return response.request().newBuilder()
                    .header("Proxy-Authorization", credential)
                    .build();
        };
    }

    /** 安全释放独立 OkHttpClient 持有的连接池与后台线程池。 */
    public static void closeQuietly(OkHttpClient client) {
        if (client == null) return;
        try {
            client.dispatcher().executorService().shutdown();
        } catch (Exception ignored) {
            // ignore shutdown error
        }
        try {
            client.connectionPool().evictAll();
        } catch (Exception ignored) {
            // ignore shutdown error
        }
        try {
            if (client.cache() != null) {
                client.cache().close();
            }
        } catch (Exception ignored) {
            // ignore shutdown error
        }
    }

    private static int priorResponseCount(Response response) {
        int count = 1;
        Response prior = response.priorResponse();
        while (prior != null) {
            count++;
            prior = prior.priorResponse();
        }
        return count;
    }

    // ---------- 通用延迟委托 Socket 基类（兼容 OkHttp connect 前预置 setSoTimeout / setTcpNoDelay） ----------

    private abstract static class DeferredDelegatingSocket extends Socket {
        protected volatile Socket delegate;
        private volatile boolean closed;

        private Integer pendingSoTimeout;
        private Boolean pendingTcpNoDelay;
        private Boolean pendingKeepAlive;
        private Integer pendingReceiveBufferSize;
        private Integer pendingSendBufferSize;
        private Boolean pendingOobInline;
        private Integer pendingSoLinger;
        private Integer pendingTrafficClass;

        protected final void finishConnect(Socket connected) throws IOException {
            if (closed) {
                closeSocketQuietly(connected);
                throw new SocketException("Socket closed");
            }
            applyPendingOptions(connected);
            this.delegate = connected;
        }

        private void applyPendingOptions(Socket s) throws SocketException {
            if (pendingSoTimeout != null) s.setSoTimeout(pendingSoTimeout);
            if (pendingTcpNoDelay != null) s.setTcpNoDelay(pendingTcpNoDelay);
            if (pendingKeepAlive != null) s.setKeepAlive(pendingKeepAlive);
            if (pendingReceiveBufferSize != null) s.setReceiveBufferSize(pendingReceiveBufferSize);
            if (pendingSendBufferSize != null) s.setSendBufferSize(pendingSendBufferSize);
            if (pendingOobInline != null) s.setOOBInline(pendingOobInline);
            if (pendingSoLinger != null) s.setSoLinger(pendingSoLinger >= 0, Math.max(0, pendingSoLinger));
            if (pendingTrafficClass != null) s.setTrafficClass(pendingTrafficClass);
        }

        protected final Socket requireDelegate() throws SocketException {
            Socket s = delegate;
            if (s == null) throw new SocketException("Socket is not connected");
            return s;
        }

        @Override
        public void bind(SocketAddress bindpoint) throws IOException {
            Socket s = delegate;
            if (s != null) s.bind(bindpoint);
        }

        @Override
        public InetAddress getInetAddress() {
            Socket s = delegate;
            return s == null ? null : s.getInetAddress();
        }

        @Override
        public InetAddress getLocalAddress() {
            Socket s = delegate;
            return s == null ? InetAddress.getLoopbackAddress() : s.getLocalAddress();
        }

        @Override
        public int getPort() {
            Socket s = delegate;
            return s == null ? 0 : s.getPort();
        }

        @Override
        public int getLocalPort() {
            Socket s = delegate;
            return s == null ? -1 : s.getLocalPort();
        }

        @Override
        public SocketAddress getRemoteSocketAddress() {
            Socket s = delegate;
            return s == null ? null : s.getRemoteSocketAddress();
        }

        @Override
        public SocketAddress getLocalSocketAddress() {
            Socket s = delegate;
            return s == null ? null : s.getLocalSocketAddress();
        }

        @Override
        public SocketChannel getChannel() {
            Socket s = delegate;
            return s == null ? null : s.getChannel();
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return requireDelegate().getInputStream();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return requireDelegate().getOutputStream();
        }

        @Override
        public void setTcpNoDelay(boolean on) throws SocketException {
            pendingTcpNoDelay = on;
            Socket s = delegate;
            if (s != null) s.setTcpNoDelay(on);
        }

        @Override
        public boolean getTcpNoDelay() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getTcpNoDelay() : Boolean.TRUE.equals(pendingTcpNoDelay);
        }

        @Override
        public void setSoLinger(boolean on, int linger) throws SocketException {
            pendingSoLinger = on ? linger : -1;
            Socket s = delegate;
            if (s != null) s.setSoLinger(on, linger);
        }

        @Override
        public int getSoLinger() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getSoLinger() : (pendingSoLinger == null ? -1 : pendingSoLinger);
        }

        @Override
        public void sendUrgentData(int data) throws IOException {
            requireDelegate().sendUrgentData(data);
        }

        @Override
        public void setOOBInline(boolean on) throws SocketException {
            pendingOobInline = on;
            Socket s = delegate;
            if (s != null) s.setOOBInline(on);
        }

        @Override
        public boolean getOOBInline() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getOOBInline() : Boolean.TRUE.equals(pendingOobInline);
        }

        @Override
        public synchronized void setSoTimeout(int timeout) throws SocketException {
            pendingSoTimeout = timeout;
            Socket s = delegate;
            if (s != null) s.setSoTimeout(timeout);
        }

        @Override
        public synchronized int getSoTimeout() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getSoTimeout() : (pendingSoTimeout == null ? 0 : pendingSoTimeout);
        }

        @Override
        public synchronized void setSendBufferSize(int size) throws SocketException {
            pendingSendBufferSize = size;
            Socket s = delegate;
            if (s != null) s.setSendBufferSize(size);
        }

        @Override
        public synchronized int getSendBufferSize() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getSendBufferSize() : (pendingSendBufferSize == null ? 0 : pendingSendBufferSize);
        }

        @Override
        public synchronized void setReceiveBufferSize(int size) throws SocketException {
            pendingReceiveBufferSize = size;
            Socket s = delegate;
            if (s != null) s.setReceiveBufferSize(size);
        }

        @Override
        public synchronized int getReceiveBufferSize() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getReceiveBufferSize() : (pendingReceiveBufferSize == null ? 0 : pendingReceiveBufferSize);
        }

        @Override
        public void setKeepAlive(boolean on) throws SocketException {
            pendingKeepAlive = on;
            Socket s = delegate;
            if (s != null) s.setKeepAlive(on);
        }

        @Override
        public boolean getKeepAlive() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getKeepAlive() : Boolean.TRUE.equals(pendingKeepAlive);
        }

        @Override
        public void setTrafficClass(int tc) throws SocketException {
            pendingTrafficClass = tc;
            Socket s = delegate;
            if (s != null) s.setTrafficClass(tc);
        }

        @Override
        public int getTrafficClass() throws SocketException {
            Socket s = delegate;
            return s != null ? s.getTrafficClass() : (pendingTrafficClass == null ? 0 : pendingTrafficClass);
        }

        @Override
        public void shutdownInput() throws IOException {
            Socket s = delegate;
            if (s != null) s.shutdownInput();
        }

        @Override
        public void shutdownOutput() throws IOException {
            Socket s = delegate;
            if (s != null) s.shutdownOutput();
        }

        @Override
        public boolean isConnected() {
            Socket s = delegate;
            return s != null && s.isConnected();
        }

        @Override
        public boolean isBound() {
            Socket s = delegate;
            return s != null && s.isBound();
        }

        @Override
        public boolean isClosed() {
            Socket s = delegate;
            return closed || (s != null && s.isClosed());
        }

        @Override
        public boolean isInputShutdown() {
            Socket s = delegate;
            return s != null && s.isInputShutdown();
        }

        @Override
        public boolean isOutputShutdown() {
            Socket s = delegate;
            return s != null && s.isOutputShutdown();
        }

        @Override
        public synchronized void close() throws IOException {
            closed = true;
            Socket s = delegate;
            if (s != null) {
                s.close();
            }
        }

        protected static void closeSocketQuietly(Socket socket) {
            if (socket != null) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // ignore cleanup failure
                }
            }
        }
    }

    // ---------- HTTPS Proxy（TLS-to-Proxy）SocketFactory ----------

    private static final class TlsProxySocketFactory extends SocketFactory {
        private final String proxyHost;
        private final int proxyPort;
        private final SSLSocketFactory sslSocketFactory;

        TlsProxySocketFactory(String proxyHost, int proxyPort, SSLSocketFactory sslSocketFactory) {
            this.proxyHost = proxyHost;
            this.proxyPort = proxyPort;
            this.sslSocketFactory = sslSocketFactory;
        }

        @Override
        public Socket createSocket() {
            return new TlsProxySocket(proxyHost, proxyPort, sslSocketFactory);
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            Socket s = createSocket();
            s.connect(new InetSocketAddress(host, port));
            return s;
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            Socket s = createSocket();
            s.bind(new InetSocketAddress(localHost, localPort));
            s.connect(new InetSocketAddress(host, port));
            return s;
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            Socket s = createSocket();
            s.connect(new InetSocketAddress(host, port));
            return s;
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            Socket s = createSocket();
            s.bind(new InetSocketAddress(localAddress, localPort));
            s.connect(new InetSocketAddress(address, port));
            return s;
        }
    }

    private static final class TlsProxySocket extends DeferredDelegatingSocket {
        private final String proxyHost;
        private final int proxyPort;
        private final SSLSocketFactory sslSocketFactory;

        TlsProxySocket(String proxyHost, int proxyPort, SSLSocketFactory sslSocketFactory) {
            this.proxyHost = proxyHost;
            this.proxyPort = proxyPort;
            this.sslSocketFactory = sslSocketFactory;
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            Socket plain = new Socket(Proxy.NO_PROXY);
            SSLSocket ssl = null;
            try {
                plain.connect(endpoint, timeout);
                plain.setSoTimeout(timeout > 0 ? timeout : 10_000);
                ssl = (SSLSocket) sslSocketFactory.createSocket(plain, proxyHost, proxyPort, true);
                SSLParameters params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                finishConnect(ssl);
            } catch (IOException e) {
                closeSocketQuietly(ssl != null ? ssl : plain);
                throw e;
            }
        }
    }

    // ---------- RFC 1928 + RFC 1929 SOCKS5 / SOCKS5h SocketFactory ----------

    private static final class Socks5SocketFactory extends SocketFactory {
        private final ProxyConfig proxy;

        Socks5SocketFactory(ProxyConfig proxy) {
            this.proxy = proxy;
        }

        @Override
        public Socket createSocket() {
            return new Socks5Socket(proxy);
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            Socket s = createSocket();
            s.connect(InetSocketAddress.createUnresolved(host, port));
            return s;
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            Socket s = createSocket();
            s.connect(InetSocketAddress.createUnresolved(host, port));
            return s;
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            Socket s = createSocket();
            s.connect(new InetSocketAddress(host, port));
            return s;
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            Socket s = createSocket();
            s.connect(new InetSocketAddress(address, port));
            return s;
        }
    }

    private static final class Socks5Socket extends DeferredDelegatingSocket {
        private static final byte VERSION_5 = 0x05;
        private static final byte METHOD_NO_AUTH = 0x00;
        private static final byte METHOD_USER_PASS = 0x02;
        private static final byte METHOD_NO_ACCEPTABLE = (byte) 0xFF;
        private static final byte CMD_CONNECT = 0x01;
        private static final byte ATYP_IPV4 = 0x01;
        private static final byte ATYP_DOMAIN = 0x03;
        private static final byte ATYP_IPV6 = 0x04;

        private final ProxyConfig proxy;

        Socks5Socket(ProxyConfig proxy) {
            this.proxy = proxy;
        }

        @Override
        public void connect(SocketAddress endpoint, int timeout) throws IOException {
            if (!(endpoint instanceof InetSocketAddress target)) {
                throw new IOException("Unsupported target address type for SOCKS5: " + endpoint);
            }
            Socket raw = new Socket(Proxy.NO_PROXY);
            try {
                InetSocketAddress proxyAddress = new InetSocketAddress(proxy.host(), proxy.port());
                if (proxyAddress.isUnresolved()) {
                    throw new UnknownHostException("Unable to resolve SOCKS5 proxy host: " + proxy.host());
                }
                raw.connect(proxyAddress, timeout);
                raw.setSoTimeout(timeout > 0 ? timeout : 10_000);

                InputStream in = raw.getInputStream();
                OutputStream out = raw.getOutputStream();

                // 1. 认证方法协商（RFC 1928）
                if (proxy.hasCredentials()) {
                    out.write(new byte[] {VERSION_5, 0x02, METHOD_NO_AUTH, METHOD_USER_PASS});
                } else {
                    out.write(new byte[] {VERSION_5, 0x01, METHOD_NO_AUTH});
                }
                out.flush();

                byte[] methodReply = readExactly(in, 2);
                if (methodReply[0] != VERSION_5) {
                    throw new IOException("Invalid SOCKS5 version in greeting response: " + (methodReply[0] & 0xFF));
                }
                byte chosenMethod = methodReply[1];
                if (chosenMethod == METHOD_NO_ACCEPTABLE) {
                    throw new IOException("SOCKS5 proxy rejected all offered authentication methods");
                }
                if (chosenMethod == METHOD_USER_PASS) {
                    if (!proxy.hasCredentials()) {
                        throw new IOException("SOCKS5 proxy requires username/password authentication");
                    }
                    performUserPassAuth(in, out);
                } else if (chosenMethod != METHOD_NO_AUTH) {
                    throw new IOException("SOCKS5 proxy selected unsupported authentication method: " + (chosenMethod & 0xFF));
                }

                // 2. CONNECT 目标建立隧道
                sendConnectRequest(out, target);
                readConnectReply(in, target);

                finishConnect(raw);
            } catch (IOException e) {
                closeSocketQuietly(raw);
                throw e;
            }
        }

        private void performUserPassAuth(InputStream in, OutputStream out) throws IOException {
            byte[] user = proxy.username().getBytes(StandardCharsets.UTF_8);
            byte[] pass = (proxy.password() == null ? "" : proxy.password()).getBytes(StandardCharsets.UTF_8);
            if (user.length > 255 || pass.length > 255) {
                throw new IOException("SOCKS5 username or password exceeds 255 bytes");
            }
            ByteArrayOutputStream req = new ByteArrayOutputStream(3 + user.length + pass.length);
            req.write(0x01); // RFC 1929 subnegotiation version
            req.write(user.length);
            req.write(user);
            req.write(pass.length);
            req.write(pass);
            out.write(req.toByteArray());
            out.flush();

            byte[] reply = readExactly(in, 2);
            if (reply[0] != 0x01 || reply[1] != 0x00) {
                throw new IOException("SOCKS5 authentication failed (status=" + (reply[1] & 0xFF) + ")");
            }
        }

        private void sendConnectRequest(OutputStream out, InetSocketAddress target) throws IOException {
            ByteArrayOutputStream req = new ByteArrayOutputStream(32);
            req.write(VERSION_5);
            req.write(CMD_CONNECT);
            req.write(0x00); // RSV

            if (proxy.isRemoteDnsSocks() || target.isUnresolved() || target.getAddress() == null) {
                byte[] hostBytes = target.getHostString().getBytes(StandardCharsets.UTF_8);
                if (hostBytes.length > 255) {
                    throw new IOException("Target hostname exceeds SOCKS5 limit (255 bytes): " + target.getHostString());
                }
                req.write(ATYP_DOMAIN);
                req.write(hostBytes.length);
                req.write(hostBytes);
            } else {
                byte[] addr = target.getAddress().getAddress();
                if (addr.length == 4) {
                    req.write(ATYP_IPV4);
                    req.write(addr);
                } else if (addr.length == 16) {
                    req.write(ATYP_IPV6);
                    req.write(addr);
                } else {
                    throw new IOException("Unsupported IP address length: " + addr.length);
                }
            }
            int targetPort = target.getPort();
            req.write((targetPort >>> 8) & 0xFF);
            req.write(targetPort & 0xFF);

            out.write(req.toByteArray());
            out.flush();
        }

        private void readConnectReply(InputStream in, InetSocketAddress target) throws IOException {
            byte[] header = readExactly(in, 4);
            if (header[0] != VERSION_5) {
                throw new IOException("Invalid SOCKS5 version in connect reply: " + (header[0] & 0xFF));
            }
            int rep = header[1] & 0xFF;
            byte atyp = header[3];
            switch (atyp) {
                case ATYP_IPV4 -> readExactly(in, 4 + 2);
                case ATYP_IPV6 -> readExactly(in, 16 + 2);
                case ATYP_DOMAIN -> {
                    int len = readExactly(in, 1)[0] & 0xFF;
                    readExactly(in, len + 2);
                }
                default -> throw new IOException("Invalid SOCKS5 ATYP in connect reply: " + (atyp & 0xFF));
            }
            if (rep != 0x00) {
                throw new IOException("SOCKS5 connect to " + target.getHostString() + ":" + target.getPort()
                        + " failed: " + describeReplyCode(rep));
            }
        }

        private static byte[] readExactly(InputStream in, int len) throws IOException {
            byte[] buf = new byte[len];
            int offset = 0;
            while (offset < len) {
                int n = in.read(buf, offset, len - offset);
                if (n < 0) {
                    throw new EOFException("Unexpected EOF during SOCKS5 handshake");
                }
                offset += n;
            }
            return buf;
        }

        private static String describeReplyCode(int code) {
            return switch (code) {
                case 0x01 -> "general SOCKS server failure";
                case 0x02 -> "connection not allowed by ruleset";
                case 0x03 -> "network unreachable";
                case 0x04 -> "host unreachable";
                case 0x05 -> "connection refused";
                case 0x06 -> "TTL expired";
                case 0x07 -> "command not supported";
                case 0x08 -> "address type not supported";
                default -> "code 0x" + Integer.toHexString(code);
            };
        }
    }
}
