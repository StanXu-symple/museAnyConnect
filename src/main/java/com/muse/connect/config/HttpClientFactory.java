package com.muse.connect.config;

import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.security.OutboundTargetPolicy;
import com.muse.connect.security.SafeDnsResolver;
import com.muse.connect.security.SafeIpValidator;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.entity.mime.HttpMultipartMode;
import org.apache.hc.client5.http.entity.mime.MultipartEntityBuilder;
import org.apache.hc.client5.http.impl.DefaultClientConnectionReuseStrategy;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.impl.routing.DefaultProxyRoutePlanner;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.http.io.support.ClassicRequestBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 基于 Apache HttpClient 5 的安全出站 HTTP 执行工厂。
 * <p>
 * 核心安全基线：
 * 1) 强制 {@code disableRedirectHandling()}，彻底禁用 301/302/307/308 自动重定向，杜绝重定向跳内网与认证头泄露；
 * 2) 强制 {@code disableCookieManagement()} 与 {@code disableAuthCaching()}，避免跨连接器会话串号；
 * 3) 双连接池严格隔离：
 *    - 公网官方通道（X / Telegram Bot）：绑定 {@link SafeDnsResolver.Mode#PUBLIC_OFFICIAL}，传输层校验与 TCP 建连原子绑定，根治 DNS Rebinding；
 *    - 本机侧车通道（Telegram USER_SESSION）：绑定 {@link SafeDnsResolver.Mode#LOOPBACK_PINNED}，仅允许直连精确 {@code 127.0.0.1}，不走代理；
 * 4) 响应体读取硬封顶（默认 8MB），防止异常上游撑爆轻量 JVM 堆内存。
 */
@Component
public class HttpClientFactory implements DisposableBean {

    private static final int MAX_CONN_TOTAL = 32;
    private static final int MAX_CONN_PER_ROUTE = 16;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;

    private final OutboundTargetPolicy targetPolicy;
    private final ConcurrentHashMap<String, CloseableHttpClient> publicClients = new ConcurrentHashMap<>();
    private final CloseableHttpClient bridgeClient;

    public HttpClientFactory(OutboundTargetPolicy targetPolicy) {
        this.targetPolicy = targetPolicy;
        this.bridgeClient = buildBridgeClient();
    }

    /**
     * 通过公网官方通道执行出站 HTTP 请求（用于 X 与 Telegram Bot）。
     * 调用方须先通过 {@link OutboundTargetPolicy} 校验目标 URI 属于官方 HTTPS 白名单。
     */
    public OutboundHttpResponse executePublic(
            ConnectorConfig config,
            String method,
            URI uri,
            Map<String, String> headers,
            String body,
            String contentType,
            int timeoutMs
    ) throws IOException {
        CloseableHttpClient client = getPublicClient(config);
        HttpEntity entity = null;
        if (body != null) {
            ContentType ct = StringUtils.hasText(contentType)
                    ? ContentType.create(contentType, StandardCharsets.UTF_8)
                    : ContentType.APPLICATION_JSON;
            entity = new StringEntity(body, ct);
        }
        return executeWithClient(client, method, uri, headers, entity, timeoutMs);
    }

    /**
     * 通过公网官方通道执行出站 multipart/form-data 二进制分片上传（用于 X 媒体上传 APPEND）。
     * 复用与 {@link #executePublic} 相同的安全连接池、{@link SafeDnsResolver} 与禁重定向基线。
     */
    public OutboundHttpResponse executePublicMultipart(
            ConnectorConfig config,
            URI uri,
            Map<String, String> headers,
            String fileFieldName,
            String fileName,
            String fileContentType,
            byte[] fileBytes,
            Map<String, String> textFields,
            int timeoutMs
    ) throws IOException {
        CloseableHttpClient client = getPublicClient(config);
        MultipartEntityBuilder multipart = MultipartEntityBuilder.create()
                .setMode(HttpMultipartMode.STRICT);
        if (textFields != null) {
            for (Map.Entry<String, String> entry : textFields.entrySet()) {
                if (StringUtils.hasText(entry.getKey()) && entry.getValue() != null) {
                    multipart.addTextBody(entry.getKey(), entry.getValue(), ContentType.TEXT_PLAIN.withCharset(StandardCharsets.UTF_8));
                }
            }
        }
        ContentType binaryType = StringUtils.hasText(fileContentType)
                ? ContentType.create(fileContentType)
                : ContentType.APPLICATION_OCTET_STREAM;
        multipart.addBinaryBody(fileFieldName, fileBytes, binaryType, fileName);
        return executeWithClient(client, HttpConstants.METHOD_POST, uri, headers, multipart.build(), timeoutMs);
    }

    /**
     * 通过本机侧车专用直连通道执行出站 POST 请求（严格钉死 127.0.0.1、固定端口与 /bridge/* 白名单路径，永不跟随重定向，永不走业务代理）。
     */
    public OutboundHttpResponse executeBridge(
            URI uri,
            Map<String, String> headers,
            String jsonBody,
            int timeoutMs
    ) throws IOException {
        targetPolicy.assertPinnedBridgeUri(uri);
        HttpEntity entity = jsonBody != null
                ? new StringEntity(jsonBody, ContentType.create(HttpConstants.MIME_APPLICATION_JSON, StandardCharsets.UTF_8))
                : null;
        return executeWithClient(
                bridgeClient,
                HttpConstants.METHOD_POST,
                uri,
                headers,
                entity,
                timeoutMs
        );
    }

    public int resolveTimeoutMs(ConnectorConfig config, int defaultTimeoutMs) {
        Integer custom = config != null ? config.getTimeoutMs() : null;
        return (custom != null && custom > 0) ? custom : defaultTimeoutMs;
    }

    @Override
    public void destroy() {
        closeQuietly(bridgeClient);
        for (CloseableHttpClient client : publicClients.values()) {
            closeQuietly(client);
        }
        publicClients.clear();
    }

    /**
     * 获取公网官方通道客户端：完全忽略连接器级 proxyHost/proxyPort（防止应用层借代理探测内网或绕过 SafeDnsResolver），
     * 默认严格直连并绑定 {@link SafeDnsResolver.Mode#PUBLIC_OFFICIAL}；仅当运维在服务端静态配置
     * {@code MUSE_OUTBOUND_PROXY_URL} 时才经由该固定代理转发官方 HTTPS 请求。
     */
    private CloseableHttpClient getPublicClient(ConnectorConfig config) {
        Optional<OutboundTargetPolicy.ServerProxy> serverProxy = targetPolicy.resolveServerHttpProxy();
        String cacheKey = serverProxy
                .map(p -> p.host() + HttpConstants.COLON + p.port())
                .orElse(HttpConstants.PROXY_DIRECT_KEY);

        return publicClients.computeIfAbsent(cacheKey, key -> {
            if (HttpConstants.PROXY_DIRECT_KEY.equals(key)) {
                SafeDnsResolver publicResolver = new SafeDnsResolver(
                        SafeDnsResolver.Mode.PUBLIC_OFFICIAL,
                        targetPolicy::isTestLoopbackActive
                );
                return buildClient(publicResolver, null, MAX_CONN_TOTAL, MAX_CONN_PER_ROUTE);
            }
            OutboundTargetPolicy.ServerProxy sp = serverProxy.orElseThrow();
            // 仅使用运维静态配置代理时，目标域名已由 OutboundTargetPolicy 锁定为官方 HTTPS，
            // 对代理主机本身仍强制拦截云元数据与链路本地段
            DnsResolver proxySafeResolver = new ProxyMetadataBlockingDnsResolver();
            HttpHost proxy = new HttpHost(HttpConstants.SCHEME_HTTP, sp.host(), sp.port());
            return buildClient(proxySafeResolver, proxy, MAX_CONN_TOTAL, MAX_CONN_PER_ROUTE);
        });
    }

    private CloseableHttpClient buildBridgeClient() {
        SafeDnsResolver loopbackResolver = new SafeDnsResolver(SafeDnsResolver.Mode.LOOPBACK_PINNED, () -> false);
        return buildClient(loopbackResolver, null, 16, 16);
    }

    private CloseableHttpClient buildClient(
            DnsResolver dnsResolver,
            HttpHost proxyHost,
            int maxTotal,
            int maxPerRoute
    ) {
        ConnectionConfig connConfig = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(DEFAULT_CONNECT_TIMEOUT_MS))
                .setSocketTimeout(Timeout.ofMilliseconds(30_000))
                .setValidateAfterInactivity(TimeValue.ZERO_MILLISECONDS)
                .build();

        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(dnsResolver)
                .setDefaultConnectionConfig(connConfig)
                .setMaxConnTotal(maxTotal)
                .setMaxConnPerRoute(maxPerRoute)
                .build();

        HttpClientBuilder builder = HttpClients.custom()
                .setConnectionManager(cm)
                .setConnectionReuseStrategy((request, response, context) ->
                        response.getCode() >= 200 && response.getCode() < 300
                                && DefaultClientConnectionReuseStrategy.INSTANCE.keepAlive(request, response, context))
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableAuthCaching()
                .disableAutomaticRetries();

        if (proxyHost != null) {
            builder.setRoutePlanner(new DefaultProxyRoutePlanner(proxyHost));
        }
        return builder.build();
    }

    private OutboundHttpResponse executeWithClient(
            CloseableHttpClient client,
            String method,
            URI uri,
            Map<String, String> headers,
            HttpEntity entity,
            int timeoutMs
    ) throws IOException {
        int safeTimeout = Math.max(1000, timeoutMs);
        RequestConfig requestConfig = RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(Math.min(safeTimeout, DEFAULT_CONNECT_TIMEOUT_MS)))
                .setResponseTimeout(Timeout.ofMilliseconds(safeTimeout))
                .setRedirectsEnabled(false)
                .build();

        ClassicRequestBuilder reqBuilder = ClassicRequestBuilder.create(method)
                .setUri(uri);

        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                if (StringUtils.hasText(entry.getKey()) && entry.getValue() != null) {
                    if (entity != null && HttpConstants.HEADER_CONTENT_TYPE.equalsIgnoreCase(entry.getKey())) {
                        continue;
                    }
                    reqBuilder.addHeader(entry.getKey(), entry.getValue());
                }
            }
        }
        if (entity != null) {
            reqBuilder.setEntity(entity);
        }

        ClassicHttpRequest request = reqBuilder.build();
        HttpClientContext context = HttpClientContext.create();
        context.setRequestConfig(requestConfig);
        return client.execute(request, context, response -> {
            int status = response.getCode();
            String respBody = readBoundedBody(response.getEntity());
            return new OutboundHttpResponse(status, respBody);
        });
    }

    private String readBoundedBody(HttpEntity entity) throws IOException {
        if (entity == null) {
            return RouteConstants.EMPTY;
        }
        try (InputStream in = entity.getContent()) {
            if (in == null) {
                return RouteConstants.EMPTY;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException(
                            ExceptionMessageConstants.OUTBOUND_RESPONSE_TOO_LARGE_FMT.formatted(MAX_RESPONSE_BYTES)
                    );
                }
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private void closeQuietly(CloseableHttpClient client) {
        if (client != null) {
            try {
                client.close();
            } catch (IOException ignored) {
                // 停机清理忽略关闭异常
            }
        }
    }

    /** 代理通道 DNS 解析器：允许解析用户本地/内网代理，但严禁解析到云元数据或链路本地地址 */
    private static final class ProxyMetadataBlockingDnsResolver implements DnsResolver {
        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            if (SafeIpValidator.isCloudMetadataHostname(host)) {
                throw new UnknownHostException(
                        ExceptionMessageConstants.OUTBOUND_DNS_BLOCKED_FMT.formatted(host, host)
                );
            }
            InetAddress[] resolved = SystemDefaultDnsResolver.INSTANCE.resolve(host);
            for (InetAddress addr : resolved) {
                if (SafeIpValidator.isCloudMetadataOrLinkLocal(addr)) {
                    throw new UnknownHostException(
                            ExceptionMessageConstants.OUTBOUND_DNS_BLOCKED_FMT.formatted(addr.getHostAddress(), host)
                    );
                }
            }
            return resolved;
        }

        @Override
        public String resolveCanonicalHostname(String host) throws UnknownHostException {
            return host;
        }
    }

    /** 统一封装的出站 HTTP 响应模型 */
    public record OutboundHttpResponse(int statusCode, String body) {}
}
