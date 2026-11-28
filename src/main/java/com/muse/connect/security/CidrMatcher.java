package com.muse.connect.security;

import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.SecurityConstants;
import com.muse.connect.service.ConnectorException;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 纯 JDK 实现的 IPv4 / IPv6 与 CIDR 网段匹配器（零外部依赖）。
 * 支持单 IP、CIDR 前缀以及 IPv4 映射 IPv6 地址（::ffff:a.b.c.d）自动归一化匹配。
 */
public final class CidrMatcher {

    private static final CidrMatcher EMPTY = new CidrMatcher(List.of());

    private final List<CidrRule> rules;

    private CidrMatcher(List<CidrRule> rules) {
        this.rules = List.copyOf(rules);
    }

    /** 解析逗号或换行分隔的 IP / CIDR 规则字符串；输入非法时抛出 400 异常 */
    public static CidrMatcher parse(String rawRules) {
        if (!StringUtils.hasText(rawRules)) {
            return EMPTY;
        }
        List<CidrRule> parsed = new ArrayList<>();
        for (String token : rawRules.split(SecurityConstants.LIST_SPLIT_REGEX)) {
            String item = token.trim();
            if (item.isEmpty()) {
                continue;
            }
            parsed.add(parseSingleRule(item));
        }
        return parsed.isEmpty() ? EMPTY : new CidrMatcher(parsed);
    }

    /** 校验并规范化 IP / CIDR 列表为标准逗号分隔文本 */
    public static String normalizeAndValidate(String rawRules) {
        CidrMatcher matcher = parse(rawRules);
        if (matcher.isEmpty()) {
            return "";
        }
        return matcher.rules.stream()
                .map(CidrRule::canonical)
                .collect(Collectors.joining(SecurityConstants.LIST_JOIN_DELIMITER));
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /** 判断指定 IP 是否命中任一规则；当规则为空时返回 false */
    public boolean matches(String ipAddress) {
        if (rules.isEmpty() || !StringUtils.hasText(ipAddress)) {
            return false;
        }
        byte[] target = parseIpBytes(ipAddress.trim());
        if (target == null) {
            return false;
        }
        for (CidrRule rule : rules) {
            if (rule.matches(target)) {
                return true;
            }
        }
        return false;
    }

    private static CidrRule parseSingleRule(String item) {
        String ipPart = item;
        int prefixLength = -1;
        int slashIdx = item.indexOf(SecurityConstants.CIDR_SLASH);
        if (slashIdx >= 0) {
            if (item.indexOf(SecurityConstants.CIDR_SLASH, slashIdx + 1) >= 0) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST,
                        ExceptionMessageConstants.SECURITY_INVALID_CIDR_FMT.formatted(item));
            }
            ipPart = item.substring(0, slashIdx).trim();
            String prefixText = item.substring(slashIdx + 1).trim();
            try {
                prefixLength = Integer.parseInt(prefixText);
            } catch (NumberFormatException ex) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST,
                        ExceptionMessageConstants.SECURITY_INVALID_CIDR_FMT.formatted(item));
            }
        }

        byte[] addressBytes = parseIpBytes(ipPart);
        if (addressBytes == null) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.SECURITY_INVALID_CIDR_FMT.formatted(item));
        }
        int maxBits = addressBytes.length * 8;
        if (prefixLength < 0) {
            prefixLength = maxBits;
        }
        if (prefixLength > maxBits) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST,
                    ExceptionMessageConstants.SECURITY_INVALID_CIDR_FMT.formatted(item));
        }

        byte[] maskedNetwork = applyMask(addressBytes, prefixLength);
        String canonical = ipPart + (slashIdx >= 0 ? SecurityConstants.CIDR_SLASH + prefixLength : "");
        return new CidrRule(maskedNetwork, prefixLength, canonical);
    }

    /**
     * 仅接受纯数值 IPv4 / IPv6 字面量，拒绝触发 DNS 解析的域名输入，
     * 并将 IPv4-mapped IPv6（::ffff:a.b.c.d）归一化为 4 字节 IPv4。
     */
    private static byte[] parseIpBytes(String rawIp) {
        if (!isIpLiteral(rawIp)) {
            return null;
        }
        try {
            // 去除 IPv6 可能的方括号与接口作用域后缀（如 %lo0）
            String cleaned = stripZoneAndBrackets(rawIp);
            byte[] raw = InetAddress.getByName(cleaned).getAddress();
            return normalizeMappedIpv4(raw);
        } catch (UnknownHostException ex) {
            return null;
        }
    }

    private static boolean isIpLiteral(String rawIp) {
        String cleaned = stripZoneAndBrackets(rawIp);
        if (cleaned.isEmpty()) {
            return false;
        }
        boolean hasColon = cleaned.indexOf(':') >= 0;
        boolean hasDot = cleaned.indexOf('.') >= 0;
        if (!hasColon && !hasDot) {
            return false;
        }
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            boolean validIpv4Char = (c >= '0' && c <= '9') || c == '.';
            boolean validIpv6Char = validIpv4Char || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F') || c == ':';
            if (hasColon ? !validIpv6Char : !validIpv4Char) {
                return false;
            }
        }
        return true;
    }

    private static String stripZoneAndBrackets(String raw) {
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        int zoneIdx = s.indexOf('%');
        if (zoneIdx > 0) {
            s = s.substring(0, zoneIdx);
        }
        return s;
    }

    private static byte[] normalizeMappedIpv4(byte[] bytes) {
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

    private static byte[] applyMask(byte[] address, int prefixLength) {
        byte[] masked = new byte[address.length];
        int fullBytes = prefixLength / 8;
        int remainingBits = prefixLength % 8;
        System.arraycopy(address, 0, masked, 0, fullBytes);
        if (remainingBits > 0 && fullBytes < address.length) {
            int bitMask = (~0) << (8 - remainingBits);
            masked[fullBytes] = (byte) (address[fullBytes] & bitMask);
        }
        return masked;
    }

    private record CidrRule(byte[] networkBytes, int prefixLength, String canonical) {
        boolean matches(byte[] candidate) {
            if (candidate.length != networkBytes.length) {
                return false;
            }
            int fullBytes = prefixLength / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (candidate[i] != networkBytes[i]) {
                    return false;
                }
            }
            int remainingBits = prefixLength % 8;
            if (remainingBits > 0 && fullBytes < networkBytes.length) {
                int bitMask = (~0) << (8 - remainingBits);
                return (candidate[fullBytes] & bitMask) == (networkBytes[fullBytes] & bitMask);
            }
            return true;
        }
    }
}
