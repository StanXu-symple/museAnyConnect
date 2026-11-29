package com.muse.connect.security;

import com.muse.connect.constant.XRelayConstants;
import org.springframework.util.StringUtils;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * 出站目标 IP 安全校验器（IPv4 / IPv6 / IPv4-mapped IPv6）。
 * 用于在 Apache HttpClient 5 传输层 {@link SafeDnsResolver} 建连前精确阻断私网、回环、链路本地、CGNAT 与云元数据地址。
 */
public final class SafeIpValidator {

    private SafeIpValidator() {
    }

    /** 判断主机名是否为已知云元数据保留域名 */
    public static boolean isCloudMetadataHostname(String host) {
        if (!StringUtils.hasText(host)) {
            return false;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return XRelayConstants.HOST_METADATA_GOOGLE.equals(normalized)
                || XRelayConstants.HOST_METADATA_GOOG.equals(normalized)
                || normalized.endsWith("." + XRelayConstants.HOST_METADATA_GOOGLE);
    }

    /** 判断地址是否严格等于 IPv4 回环地址 127.0.0.1（不支持 127.0.0.2 或其他回环段） */
    public static boolean isExactIpv4Loopback(InetAddress address) {
        if (address == null) {
            return false;
        }
        byte[] bytes = unwrapMappedIpv4(address.getAddress());
        return bytes.length == 4
                && bytes[0] == 127
                && bytes[1] == 0
                && bytes[2] == 0
                && bytes[3] == 1;
    }

    /** 判断 IP 是否属于云元数据或链路本地保留段（169.254.0.0/16、fe80::/10、fd00:ec2::254 等） */
    public static boolean isCloudMetadataOrLinkLocal(InetAddress address) {
        if (address == null) {
            return true;
        }
        byte[] bytes = unwrapMappedIpv4(address.getAddress());
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            // 169.254.0.0/16（AWS/GCP/Azure/阿里云等云实例元数据服务）
            return b0 == 169 && b1 == 254;
        }
        if (bytes.length == 16) {
            // fe80::/10（IPv6 链路本地地址）
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) {
                return true;
            }
            // fd00:ec2::254（AWS IPv6 IMDS）
            if (b0 == 0xFD && b1 == 0x00 && (bytes[2] & 0xFF) == 0x0E && (bytes[3] & 0xFF) == 0xC2) {
                return true;
            }
        }
        return address.isLinkLocalAddress();
    }

    /**
     * 判断 IP 是否为严格公网可路由地址。
     * 拦截所有未指定、回环、私网（RFC 1918）、CGNAT/Tailscale（100.64.0.0/10）、
     * 链路本地/云元数据（169.254.0.0/16）、基准测试段、多播、IPv6 ULA（fc00::/7）与保留段。
     */
    public static boolean isPublicRoutable(InetAddress address) {
        if (address == null) {
            return false;
        }
        if (isCloudMetadataOrLinkLocal(address)) {
            return false;
        }
        byte[] bytes = unwrapMappedIpv4(address.getAddress());
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            int b2 = bytes[2] & 0xFF;
            // 0.0.0.0/8（本网络/未指定）
            if (b0 == 0) return false;
            // 10.0.0.0/8（RFC 1918 私网）
            if (b0 == 10) return false;
            // 100.64.0.0/10（RFC 6598 运营商级 NAT / Tailscale）
            if (b0 == 100 && b1 >= 64 && b1 <= 127) return false;
            // 127.0.0.0/8（回环）
            if (b0 == 127) return false;
            // 169.254.0.0/16（链路本地 / 云元数据）
            if (b0 == 169 && b1 == 254) return false;
            // 172.16.0.0/12（RFC 1918 私网 / Docker 桥接默认网段）
            if (b0 == 172 && b1 >= 16 && b1 <= 31) return false;
            // 192.0.0.0/24（IETF 协议保留）、192.0.2.0/24（文档示例）
            if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return false;
            // 192.168.0.0/16（RFC 1918 私网）
            if (b0 == 192 && b1 == 168) return false;
            // 198.18.0.0/15（基准测试保留）、198.51.100.0/24（文档示例）
            if (b0 == 198 && (b1 == 18 || b1 == 19 || (b1 == 51 && b2 == 100))) return false;
            // 203.0.113.0/24（文档示例）
            if (b0 == 203 && b1 == 0 && b2 == 113) return false;
            // 224.0.0.0/4（多播）及 240.0.0.0/4（未来保留与广播 255.255.255.255）
            if (b0 >= 224) return false;
            return true;
        }
        if (bytes.length == 16) {
            if (address.isAnyLocalAddress()
                    || address.isLoopbackAddress()
                    || address.isLinkLocalAddress()
                    || address.isSiteLocalAddress()
                    || address.isMulticastAddress()) {
                return false;
            }
            int b0 = bytes[0] & 0xFF;
            // fc00::/7（IPv6 唯一本地私网 ULA）
            if ((b0 & 0xFE) == 0xFC) {
                return false;
            }
            // ::/96（IPv4 兼容保留地址）
            boolean first12Zero = true;
            for (int i = 0; i < 12; i++) {
                if (bytes[i] != 0) {
                    first12Zero = false;
                    break;
                }
            }
            if (first12Zero) {
                return false;
            }
            // 仅允许全局单播段 2000::/3（排除文档段 2001:db8::/32）
            if ((b0 & 0xE0) != 0x20) {
                return false;
            }
            if (b0 == 0x20 && (bytes[1] & 0xFF) == 0x01 && (bytes[2] & 0xFF) == 0x0D && (bytes[3] & 0xFF) == 0xB8) {
                return false;
            }
            return true;
        }
        return false;
    }

    /** 检查数值 IP 字面量（若为字面量 IP）是否命中云元数据或链路本地地址 */
    public static boolean isNumericCloudMetadataLiteral(String host) {
        if (!StringUtils.hasText(host)) {
            return false;
        }
        String cleaned = stripBracketsAndZone(host);
        if (!looksLikeIpLiteral(cleaned)) {
            return false;
        }
        try {
            InetAddress addr = InetAddress.getByName(cleaned);
            return isCloudMetadataOrLinkLocal(addr);
        } catch (UnknownHostException ex) {
            return false;
        }
    }

    /** 将 IPv4-mapped IPv6（::ffff:a.b.c.d）还原为 4 字节数组，防止通过 IPv6 映射绕过 IPv4 检查 */
    private static byte[] unwrapMappedIpv4(byte[] bytes) {
        if (bytes.length == 16) {
            boolean mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) {
                return new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            }
        }
        return bytes;
    }

    private static String stripBracketsAndZone(String raw) {
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int zoneIdx = s.indexOf('%');
        return zoneIdx > 0 ? s.substring(0, zoneIdx) : s;
    }

    private static boolean looksLikeIpLiteral(String s) {
        if (s.isEmpty()) {
            return false;
        }
        boolean hasColon = s.indexOf(':') >= 0;
        boolean hasDot = s.indexOf('.') >= 0;
        if (!hasColon && !hasDot) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ipv4 = (c >= '0' && c <= '9') || c == '.';
            boolean ipv6 = ipv4 || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':';
            if (hasColon ? !ipv6 : !ipv4) {
                return false;
            }
        }
        return true;
    }

    /** 构造精确 127.0.0.1 InetAddress 对象（零 DNS 解析） */
    public static InetAddress exactIpv4Loopback() {
        try {
            return Inet4Address.getByAddress(new byte[]{127, 0, 0, 1});
        } catch (UnknownHostException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** 判断 InetAddress 是否为 IPv6 */
    public static boolean isIpv6(InetAddress address) {
        return address instanceof Inet6Address;
    }
}
