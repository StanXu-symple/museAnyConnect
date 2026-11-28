package com.muse.connect.config;

import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.StorageConstants;
import com.muse.connect.constant.TelegramRelayConstants;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 中转网关核心运行配置属性。
 */
@ConfigurationProperties(prefix = StorageConstants.PREFIX_MUSE_RELAY)
public class AppProperties {

    /** 可选的环境变量引导 API Key（默认留空，不再回退弱默认密钥；初始化后会在内存中清除明文） */
    private String apiKey = RouteConstants.EMPTY;
    private int defaultTimeoutMs = 15000;
    private int activityBufferSize = 100;
    /** Telegram 个人账号 MTProto (gotd/td) 侧车默认地址 */
    private String telegramBridgeUrl = TelegramRelayConstants.DEFAULT_BRIDGE_URL;
    /** Telegram 个人账号侧车默认共享鉴权令牌（可选） */
    private String telegramBridgeToken = RouteConstants.EMPTY;

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = (apiKey == null || apiKey.isBlank()) ? RouteConstants.EMPTY : apiKey.trim();
    }

    /** 在内存完成摘要派生后立即清空明文引导密钥副本 */
    public void clearApiKey() {
        this.apiKey = RouteConstants.EMPTY;
    }

    public int getDefaultTimeoutMs() {
        return defaultTimeoutMs;
    }

    public void setDefaultTimeoutMs(int defaultTimeoutMs) {
        this.defaultTimeoutMs = defaultTimeoutMs > 0 ? defaultTimeoutMs : 15000;
    }

    public int getActivityBufferSize() {
        return activityBufferSize;
    }

    public void setActivityBufferSize(int activityBufferSize) {
        this.activityBufferSize = activityBufferSize > 0 ? activityBufferSize : 100;
    }

    public String getTelegramBridgeUrl() {
        return telegramBridgeUrl;
    }

    public void setTelegramBridgeUrl(String telegramBridgeUrl) {
        this.telegramBridgeUrl = (telegramBridgeUrl == null || telegramBridgeUrl.isBlank())
                ? TelegramRelayConstants.DEFAULT_BRIDGE_URL
                : telegramBridgeUrl.trim();
    }

    public String getTelegramBridgeToken() {
        return telegramBridgeToken;
    }

    public void setTelegramBridgeToken(String telegramBridgeToken) {
        this.telegramBridgeToken = telegramBridgeToken == null ? RouteConstants.EMPTY : telegramBridgeToken.trim();
    }
}
