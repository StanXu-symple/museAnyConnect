package com.muse.connect;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.muse.connect.config.RelayAuthFilter;
import com.muse.connect.model.ApiKeyScope;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.security.OutboundTargetPolicy;
import com.muse.connect.service.ApiKeyService;
import com.muse.connect.service.ApiKeyService.CreateApiKeyRequest;
import com.muse.connect.service.ApiKeyService.IssuedApiKey;
import com.muse.connect.service.ConnectorService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * X (Twitter) 媒体图片上传与图文发帖端到端集成测试：
 * 覆盖 COOKIE_AUTH（个人账号）、OAUTH1A 与 BEARER_TOKEN 三种认证模式，
 * 验证分片上传（INIT/APPEND/FINALIZE/STATUS）、Alt 文本设置、图文一体发帖（方式 B）、
 * multipart 文件上传、魔数校验及越权/参数边界拦截。
 */
@SpringBootTest
@AutoConfigureMockMvc
class XMediaRelayIntegrationTest {

    /** 最小合法 PNG 二进制头（89 50 4E 47 0D 0A 1A 0A + 占位字节） */
    private static final byte[] SAMPLE_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D
    };
    /** 最小合法 JPEG 二进制头（FF D8 FF E0 + 占位字节） */
    private static final byte[] SAMPLE_JPEG = new byte[]{
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 'J', 'F', 'I', 'F'
    };
    /** 最小合法 GIF89a 二进制头 */
    private static final byte[] SAMPLE_GIF = new byte[]{
            'G', 'I', 'F', '8', '9', 'a', 0x01, 0x00, 0x01, 0x00, 0x00, 0x00
    };

    private static HttpServer mockServer;
    private static URI mockBaseUri;
    private static final AtomicInteger mediaIdSeq = new AtomicInteger(90001);
    private static final List<String> recordedSteps = Collections.synchronizedList(new ArrayList<>());
    private static final AtomicReference<String> lastCreateTweetBody = new AtomicReference<>();
    private static final AtomicReference<String> lastV2TweetBody = new AtomicReference<>();
    private static final AtomicReference<String> lastMetadataBody = new AtomicReference<>();
    private static final AtomicReference<String> lastCookieHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastCsrfHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastOAuthHeader = new AtomicReference<>();
    private static final AtomicReference<String> lastAppendContentType = new AtomicReference<>();
    private static final AtomicInteger gifStatusCalls = new AtomicInteger(0);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ConnectorService connectorService;

    @Autowired
    private ApiKeyService apiKeyService;

    @Autowired
    private OutboundTargetPolicy targetPolicy;

    @BeforeAll
    static void startMockXServer() throws IOException {
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        // 1. COOKIE_AUTH 网页端媒体分片上传端点：/i/media/upload.json
        mockServer.createContext("/i/media/upload.json", exchange -> handleChunkedUpload(exchange, "web"));
        // 2. COOKIE_AUTH 网页端 Alt 文本元数据端点：/i/api/1.1/media/metadata/create.json
        mockServer.createContext("/i/api/1.1/media/metadata/create.json", exchange -> {
            lastCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            lastCsrfHeader.set(exchange.getRequestHeaders().getFirst("x-csrf-token"));
            lastMetadataBody.set(readBody(exchange));
            recordedSteps.add("web:METADATA");
            sendJson(exchange, 200, "{}");
        });
        // 3. COOKIE_AUTH GraphQL CreateTweet 端点
        mockServer.createContext("/i/api/graphql/mediaCreateQid/CreateTweet", exchange -> {
            lastCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
            lastCsrfHeader.set(exchange.getRequestHeaders().getFirst("x-csrf-token"));
            lastCreateTweetBody.set(readBody(exchange));
            recordedSteps.add("web:CREATE_TWEET");
            sendJson(exchange, 200, "{\"data\":{\"create_tweet\":{\"tweet_results\":{\"result\":{\"rest_id\":\"888888\"}}}}}");
        });

        // 4. OAUTH1A v1.1 媒体分片上传与元数据端点
        mockServer.createContext("/1.1/media/upload.json", exchange -> {
            lastOAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            handleChunkedUpload(exchange, "v1");
        });
        mockServer.createContext("/1.1/media/metadata/create.json", exchange -> {
            lastOAuthHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastMetadataBody.set(readBody(exchange));
            recordedSteps.add("v1:METADATA");
            sendJson(exchange, 200, "{}");
        });

        // 5. BEARER_TOKEN (OAuth 2.0 User Token) v2 媒体上传与元数据端点
        mockServer.createContext("/2/media/upload", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = exchange.getRequestURI().getRawQuery();
            String body = readBody(exchange);
            if ("/2/media/upload/initialize".equals(path)) {
                String id = String.valueOf(mediaIdSeq.incrementAndGet());
                recordedSteps.add("v2:INIT:" + id);
                sendJson(exchange, 200, "{\"data\":{\"id\":\"" + id + "\",\"expires_after_secs\":86400}}");
            } else if (path.endsWith("/append")) {
                lastAppendContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
                recordedSteps.add("v2:APPEND");
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
            } else if (path.endsWith("/finalize")) {
                recordedSteps.add("v2:FINALIZE");
                sendJson(exchange, 200, "{\"data\":{\"id\":\"90099\",\"expires_after_secs\":86400}}");
            } else if (query != null && query.contains("command=STATUS")) {
                recordedSteps.add("v2:STATUS");
                sendJson(exchange, 200, "{\"data\":{\"processing_info\":{\"state\":\"succeeded\"}}}");
            } else {
                sendJson(exchange, 404, "{\"error\":\"not found\",\"body\":" + body.length() + "}");
            }
        });
        mockServer.createContext("/2/media/metadata", exchange -> {
            lastMetadataBody.set(readBody(exchange));
            recordedSteps.add("v2:METADATA");
            sendJson(exchange, 200, "{\"data\":{\"ok\":true}}");
        });

        // 6. API v2 发推端点：/2/tweets
        mockServer.createContext("/2/tweets", exchange -> {
            lastV2TweetBody.set(readBody(exchange));
            recordedSteps.add("v2:TWEET");
            sendJson(exchange, 201, "{\"data\":{\"id\":\"777777\",\"text\":\"ok\"}}");
        });

        mockServer.start();
        mockBaseUri = URI.create("http://127.0.0.1:" + mockServer.getAddress().getPort());
    }

    @AfterAll
    static void stopMockXServer() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    @Test
    void supportsCookieAuthMediaUploadAndInlineImageTweetPosting() throws Exception {
        ConnectorProfile cookieProfile = new ConnectorProfile();
        cookieProfile.setId("x-cookie-media");
        cookieProfile.setName("X Personal Media");
        cookieProfile.setType(ConnectorType.X);
        cookieProfile.setAuthMode(AuthMode.COOKIE_AUTH);
        cookieProfile.setEnabled(true);
        ConnectorConfig cookieCfg = new ConnectorConfig();
        cookieCfg.setAuthToken("cookie-auth-token-media");
        cookieCfg.setCt0("cookie-ct0-media");
        cookieCfg.setGraphqlQueryIds("CreateTweet=mediaCreateQid");
        cookieProfile.setConfig(cookieCfg);
        connectorService.upsert(cookieProfile);

        IssuedApiKey scopedKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "X-Media-Key",
                List.of(ApiKeyScope.RELAY_X.getCode()),
                List.of("x-cookie-media"),
                "",
                0,
                7
        ));
        IssuedApiKey otherProfileKey = apiKeyService.createKey(new CreateApiKeyRequest(
                "X-Other-Profile-Key",
                List.of(ApiKeyScope.RELAY_X.getCode()),
                List.of("another-profile-only"),
                "",
                0,
                7
        ));

        targetPolicy.setTestLoopbackBaseUri(mockBaseUri);
        try {
            String apiKey = scopedKey.plainKey();

            // 1. 越权校验：未授权访问 x-cookie-media 的 API Key 调用 /media 返回 403
            mockMvc.perform(post("/api/relay/x/x-cookie-media/media")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.71");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, otherProfileKey.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "dataBase64", Base64.getEncoder().encodeToString(SAMPLE_PNG)
                            ))))
                    .andExpect(status().isForbidden());

            // 2. 独立 JSON Base64（带 Data URI + altText）上传 PNG
            recordedSteps.clear();
            String pngDataUri = "data:image/png;base64," + Base64.getEncoder().encodeToString(SAMPLE_PNG);
            MvcResult uploadJsonResult = mockMvc.perform(post("/api/relay/x/x-cookie-media/media")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.71");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "dataBase64", pngDataUri,
                                    "altText", "架构示意图"
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.mediaType").value("image/png"))
                    .andExpect(jsonPath("$.data.sizeBytes").value(SAMPLE_PNG.length))
                    .andExpect(jsonPath("$.data.altTextApplied").value(true))
                    .andReturn();

            String preUploadedMediaId = objectMapper.readTree(uploadJsonResult.getResponse().getContentAsString())
                    .path("data").path("mediaId").asText();
            assertThat(preUploadedMediaId).matches("^[0-9]+$");
            assertThat(recordedSteps).containsExactly("web:INIT", "web:APPEND", "web:FINALIZE", "web:METADATA");
            assertThat(lastCookieHeader.get()).contains("auth_token=cookie-auth-token-media", "ct0=cookie-ct0-media");
            assertThat(lastCsrfHeader.get()).isEqualTo("cookie-ct0-media");
            assertThat(lastAppendContentType.get()).startsWith("multipart/form-data");
            JsonNode metaJson = objectMapper.readTree(lastMetadataBody.get());
            assertThat(metaJson.path("media_id").asText()).isEqualTo(preUploadedMediaId);
            assertThat(metaJson.path("alt_text").path("text").asText()).isEqualTo("架构示意图");

            // 3. 独立 multipart/form-data 上传 JPEG（模拟 curl 发送 application/octet-stream 由魔数自动探测）
            recordedSteps.clear();
            MockMultipartFile jpegFile = new MockMultipartFile(
                    "file", "photo.jpg", MediaType.APPLICATION_OCTET_STREAM_VALUE, SAMPLE_JPEG
            );
            mockMvc.perform(multipart("/api/relay/x/x-cookie-media/media")
                            .file(jpegFile)
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.71");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.mediaType").value("image/jpeg"))
                    .andExpect(jsonPath("$.data.altTextApplied").value(false));
            assertThat(recordedSteps).containsExactly("web:INIT", "web:APPEND", "web:FINALIZE");

            // 4. 方式 B：单次请求混合传入已有 mediaIds + 内联 Base64 图片并直接发帖
            recordedSteps.clear();
            String tweetBody = objectMapper.writeValueAsString(Map.of(
                    "text", "带两张图发帖测试",
                    "mediaIds", List.of(preUploadedMediaId),
                    "media", List.of(Map.of(
                            "dataBase64", Base64.getEncoder().encodeToString(SAMPLE_JPEG),
                            "mediaType", "image/jpeg",
                            "altText", "第二张图说明"
                    ))
            ));
            mockMvc.perform(post("/api/relay/x/x-cookie-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.71");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(tweetBody))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data.data.create_tweet.tweet_results.result.rest_id").value("888888"));

            assertThat(recordedSteps).containsExactly(
                    "web:INIT", "web:APPEND", "web:FINALIZE", "web:METADATA", "web:CREATE_TWEET"
            );
            JsonNode createTweetJson = objectMapper.readTree(lastCreateTweetBody.get());
            JsonNode mediaEntities = createTweetJson.path("variables").path("media").path("media_entities");
            assertThat(mediaEntities.size()).isEqualTo(2);
            assertThat(mediaEntities.get(0).path("media_id").asText()).isEqualTo(preUploadedMediaId);
            assertThat(mediaEntities.get(1).path("media_id").asText()).matches("^[0-9]+$");
            assertThat(mediaEntities.get(1).path("tagged_users").isArray()).isTrue();

            // 5. GIF 异步处理轮询（FINALIZE 返回 pending -> 自动调 STATUS 直至 succeeded）+ 纯图片无正文发帖
            recordedSteps.clear();
            gifStatusCalls.set(0);
            mockMvc.perform(post("/api/relay/x/x-cookie-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.71");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "text", "",
                                    "media", List.of(Map.of(
                                            "dataBase64", Base64.getEncoder().encodeToString(SAMPLE_GIF)
                                    ))
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
            assertThat(recordedSteps).containsExactly(
                    "web:INIT", "web:APPEND", "web:FINALIZE", "web:STATUS", "web:CREATE_TWEET"
            );

            // 6. 安全边界校验：非法魔数、MIME 伪造、超 4 张、GIF 混发、非法 mediaId、空正文且无图
            // 6a. 文本伪造为 PNG
            mockMvc.perform(post("/api/relay/x/x-cookie-media/media")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.72");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "dataBase64", Base64.getEncoder().encodeToString("<script>alert(1)</script>".getBytes(StandardCharsets.UTF_8)),
                                    "mediaType", "image/png"
                            ))))
                    .andExpect(status().isBadRequest());

            // 6b. 声明 JPEG 但内容为 PNG
            mockMvc.perform(post("/api/relay/x/x-cookie-media/media")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.72");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "dataBase64", Base64.getEncoder().encodeToString(SAMPLE_PNG),
                                    "mediaType", "image/jpeg"
                            ))))
                    .andExpect(status().isBadRequest());

            // 6c. 超过 4 张图
            mockMvc.perform(post("/api/relay/x/x-cookie-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.72");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "text", "too many",
                                    "mediaIds", List.of("1", "2", "3", "4", "5")
                            ))))
                    .andExpect(status().isBadRequest());

            // 6d. GIF 与其他图片混发
            mockMvc.perform(post("/api/relay/x/x-cookie-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.72");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "text", "gif mix",
                                    "mediaIds", List.of("12345"),
                                    "media", List.of(Map.of("dataBase64", Base64.getEncoder().encodeToString(SAMPLE_GIF)))
                            ))))
                    .andExpect(status().isBadRequest());

            // 6e. 非法非数字 mediaId
            mockMvc.perform(post("/api/relay/x/x-cookie-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.72");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "text", "bad id",
                                    "mediaIds", List.of("../evil")
                            ))))
                    .andExpect(status().isBadRequest());

            // 6f. 空正文且无图
            mockMvc.perform(post("/api/relay/x/x-cookie-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.72");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, apiKey)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of("text", "   "))))
                    .andExpect(status().isBadRequest());
        } finally {
            targetPolicy.setTestLoopbackBaseUri(null);
            connectorService.delete("x-cookie-media");
            apiKeyService.deleteKey(scopedKey.record().getId());
            apiKeyService.deleteKey(otherProfileKey.record().getId());
        }
    }

    @Test
    void supportsOAuth1aAndBearerMediaUploadAndImageTweet() throws Exception {
        ConnectorProfile oauthProfile = new ConnectorProfile();
        oauthProfile.setId("x-oauth-media");
        oauthProfile.setName("X OAuth Media");
        oauthProfile.setType(ConnectorType.X);
        oauthProfile.setAuthMode(AuthMode.OAUTH1A);
        oauthProfile.setEnabled(true);
        ConnectorConfig oauthCfg = new ConnectorConfig();
        oauthCfg.setApiKey("ck");
        oauthCfg.setApiSecret("cs");
        oauthCfg.setAccessToken("at");
        oauthCfg.setAccessTokenSecret("ats");
        oauthProfile.setConfig(oauthCfg);
        connectorService.upsert(oauthProfile);

        ConnectorProfile bearerProfile = new ConnectorProfile();
        bearerProfile.setId("x-bearer-media");
        bearerProfile.setName("X Bearer Media");
        bearerProfile.setType(ConnectorType.X);
        bearerProfile.setAuthMode(AuthMode.BEARER_TOKEN);
        bearerProfile.setEnabled(true);
        ConnectorConfig bearerCfg = new ConnectorConfig();
        bearerCfg.setBearerToken("oauth2-user-token");
        bearerProfile.setConfig(bearerCfg);
        connectorService.upsert(bearerProfile);

        IssuedApiKey key = apiKeyService.createKey(new CreateApiKeyRequest(
                "X-OAuth-Bearer-Media-Key",
                List.of(ApiKeyScope.RELAY_X.getCode()),
                List.of("x-oauth-media", "x-bearer-media"),
                "",
                0,
                7
        ));

        targetPolicy.setTestLoopbackBaseUri(mockBaseUri);
        try {
            // 1. OAUTH1A 图文一体发帖（/1.1/media/upload.json + /2/tweets）
            recordedSteps.clear();
            mockMvc.perform(post("/api/relay/x/x-oauth-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.73");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, key.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "text", "OAuth1a with photo",
                                    "media", List.of(Map.of(
                                            "dataBase64", Base64.getEncoder().encodeToString(SAMPLE_PNG),
                                            "altText", "OAuth Alt"
                                    ))
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
            assertThat(lastOAuthHeader.get()).startsWith("OAuth ");
            assertThat(recordedSteps).containsExactly("v1:INIT", "v1:APPEND", "v1:FINALIZE", "v1:METADATA", "v2:TWEET");
            JsonNode oauthTweetJson = objectMapper.readTree(lastV2TweetBody.get());
            assertThat(oauthTweetJson.path("text").asText()).isEqualTo("OAuth1a with photo");
            assertThat(oauthTweetJson.path("media").path("media_ids").size()).isEqualTo(1);

            // 2. BEARER_TOKEN (OAuth 2.0 User Token) 图文一体发帖（/2/media/upload/* + /2/tweets）
            recordedSteps.clear();
            mockMvc.perform(post("/api/relay/x/x-bearer-media/tweet")
                            .with(req -> {
                                req.setRemoteAddr("198.51.100.73");
                                return req;
                            })
                            .header(RelayAuthFilter.HEADER_NAME, key.plainKey())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(Map.of(
                                    "text", "Bearer with photo",
                                    "media", List.of(Map.of(
                                            "dataBase64", Base64.getEncoder().encodeToString(SAMPLE_JPEG),
                                            "altText", "Bearer Alt"
                                    ))
                            ))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true));
            assertThat(recordedSteps).hasSize(5);
            assertThat(recordedSteps.get(0)).startsWith("v2:INIT:");
            assertThat(recordedSteps.subList(1, 5)).containsExactly("v2:APPEND", "v2:FINALIZE", "v2:METADATA", "v2:TWEET");
            JsonNode bearerTweetJson = objectMapper.readTree(lastV2TweetBody.get());
            assertThat(bearerTweetJson.path("media").path("media_ids").size()).isEqualTo(1);
        } finally {
            targetPolicy.setTestLoopbackBaseUri(null);
            connectorService.delete("x-oauth-media");
            connectorService.delete("x-bearer-media");
            apiKeyService.deleteKey(key.record().getId());
        }
    }

    private static void handleChunkedUpload(HttpExchange exchange, String prefix) throws IOException {
        lastCookieHeader.set(exchange.getRequestHeaders().getFirst("Cookie"));
        lastCsrfHeader.set(exchange.getRequestHeaders().getFirst("x-csrf-token"));
        String query = exchange.getRequestURI().getRawQuery();
        String q = query == null ? "" : query;
        readBody(exchange);
        if (q.contains("command=INIT")) {
            recordedSteps.add(prefix + ":INIT");
            String id = String.valueOf(mediaIdSeq.incrementAndGet());
            if (q.contains("tweet_gif")) {
                // 使用特定尾号标记 GIF 以便 FINALIZE 模拟异步处理
                id = id + "99";
            }
            sendJson(exchange, 202, "{\"media_id\":" + id + ",\"media_id_string\":\"" + id + "\",\"expires_after_secs\":86400}");
            return;
        }
        if (q.contains("command=APPEND")) {
            lastAppendContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            recordedSteps.add(prefix + ":APPEND");
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
            return;
        }
        if (q.contains("command=FINALIZE")) {
            recordedSteps.add(prefix + ":FINALIZE");
            if (q.contains("99")) {
                sendJson(exchange, 201, "{\"media_id_string\":\"9999\",\"processing_info\":{\"state\":\"pending\",\"check_after_secs\":0}}");
            } else {
                sendJson(exchange, 201, "{\"media_id_string\":\"90001\",\"expires_after_secs\":86400}");
            }
            return;
        }
        if (q.contains("command=STATUS")) {
            recordedSteps.add(prefix + ":STATUS");
            gifStatusCalls.incrementAndGet();
            sendJson(exchange, 200, "{\"media_id_string\":\"9999\",\"processing_info\":{\"state\":\"succeeded\"}}");
            return;
        }
        sendJson(exchange, 400, "{\"error\":\"unknown command\"}");
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }
}
