package com.muse.connect.config;

import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.StorageConstants;
import com.muse.connect.constant.TelegramRelayConstants;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 中转网关核心运行配置属性。
 * 初始中转 API Key 不再通过硬编码默认值或环境变量注入，而是统一由数据卷初始化凭据文件与控制台 {@code /api-keys} 管理。
 */
@ConfigurationProperties(prefix = StorageConstants.PREFIX_MUSE_RELAY)
public class AppProperties {

    private int defaultTimeoutMs = 15000;
    private int activityBufferSize = 100;
    /** Telegram 个人账号 MTProto (gotd/td) 侧车默认地址 */
    private String telegramBridgeUrl = TelegramRelayConstants.DEFAULT_BRIDGE_URL;
    /** Telegram 个人账号侧车默认共享鉴权令牌（可选） */
    private String telegramBridgeToken = RouteConstants.EMPTY;
    /** 服务端静态出站 HTTP 代理地址（可选，仅限运维环境变量配置，例如 http://127.0.0.1:7890；留空直连） */
    private String outboundProxyUrl = RouteConstants.EMPTY;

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

    public String getOutboundProxyUrl() {
        return outboundProxyUrl;
    }

    public void setOutboundProxyUrl(String outboundProxyUrl) {
        this.outboundProxyUrl = outboundProxyUrl == null ? RouteConstants.EMPTY : outboundProxyUrl.trim();
    }
}
