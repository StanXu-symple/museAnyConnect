package com.muse.connect.security;

import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.TelegramRelayConstants;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.springframework.util.StringUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.function.BooleanSupplier;

/**
 * 注入 Apache HttpClient 5 连接管理器的安全 DNS 解析器（传输层根治 DNS Rebinding）。
 * <p>
 * 两种隔离模式：
 * 1) {@link Mode#PUBLIC_OFFICIAL}：用于 X 与 Telegram Bot 官方 HTTPS 通道，校验全部解析结果必须为严格公网可路由 IP，
 *    只要任一记录落入私网/回环/链路本地/云元数据段即中断建连；
 * 2) {@link Mode#LOOPBACK_PINNED}：用于 Telegram 个人账号本机侧车通道，仅允许字面量 {@code 127.0.0.1}，
 *    直接返回固定回环字节（不触发 OS DNS 查询），彻底杜绝侧车通道 SSRF 与 DNS Rebinding。
 */
public class SafeDnsResolver implements DnsResolver {

    public enum Mode {
        /** 公网官方通道：仅允许公网可路由 IP */
        PUBLIC_OFFICIAL,
        /** 本机侧车通道：仅允许精确字面量 127.0.0.1 */
        LOOPBACK_PINNED
    }

    private final Mode mode;
    private final DnsResolver delegate;
    private final BooleanSupplier allowTestLoopback;

    public SafeDnsResolver(Mode mode, BooleanSupplier allowTestLoopback) {
        this(mode, SystemDefaultDnsResolver.INSTANCE, allowTestLoopback);
    }

    /** 供单元测试注入自定义模拟解析器以测试多记录/DNS Rebinding 场景 */
    SafeDnsResolver(Mode mode, DnsResolver delegate, BooleanSupplier allowTestLoopback) {
        this.mode = mode;
        this.delegate = delegate;
        this.allowTestLoopback = allowTestLoopback != null ? allowTestLoopback : () -> false;
    }

    @Override
    public InetAddress[] resolve(String host) throws UnknownHostException {
        if (!StringUtils.hasText(host)) {
            throw new UnknownHostException(ExceptionMessageConstants.OUTBOUND_TARGET_NOT_ALLOWED_PREFIX + host);
        }
        String trimmed = host.trim();

        if (mode == Mode.LOOPBACK_PINNED) {
            if (!TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST.equals(trimmed)) {
                throw new UnknownHostException(ExceptionMessageConstants.OUTBOUND_BRIDGE_DNS_BLOCKED_PREFIX + trimmed);
            }
            return new InetAddress[]{SafeIpValidator.exactIpv4Loopback()};
        }

        // 公网官方通道：拦截已知云元数据域名
        if (SafeIpValidator.isCloudMetadataHostname(trimmed)) {
            throw new UnknownHostException(
                    ExceptionMessageConstants.OUTBOUND_DNS_BLOCKED_FMT.formatted(trimmed, trimmed)
            );
        }

        // 仅当测试显式激活本地 MockServer 桩且目标为 127.0.0.1 时，允许连接测试回环桩
        if (allowTestLoopback.getAsBoolean()
                && TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST.equals(trimmed)) {
            return new InetAddress[]{SafeIpValidator.exactIpv4Loopback()};
        }

        InetAddress[] resolved = delegate.resolve(trimmed);
        if (resolved == null || resolved.length == 0) {
            throw new UnknownHostException(trimmed);
        }

        // 全量校验所有解析出的 IP，任一条落入私网/回环/元数据段即整次拒绝
        for (InetAddress address : resolved) {
            if (!SafeIpValidator.isPublicRoutable(address)) {
                throw new UnknownHostException(
                        ExceptionMessageConstants.OUTBOUND_DNS_BLOCKED_FMT.formatted(address.getHostAddress(), trimmed)
                );
            }
        }
        return resolved;
    }

    @Override
    public String resolveCanonicalHostname(String host) throws UnknownHostException {
        if (mode == Mode.LOOPBACK_PINNED) {
            if (!TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST.equals(host)) {
                throw new UnknownHostException(ExceptionMessageConstants.OUTBOUND_BRIDGE_DNS_BLOCKED_PREFIX + host);
            }
            return TelegramRelayConstants.BRIDGE_PINNED_LOOPBACK_HOST;
        }
        return host;
    }
}
