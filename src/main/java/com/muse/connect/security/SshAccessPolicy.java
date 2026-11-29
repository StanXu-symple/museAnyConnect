package com.muse.connect.security;

import com.jcraft.jsch.HostKey;
import com.jcraft.jsch.JSch;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.SshRelayConstants;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.service.ConnectorException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * SSH 命令与 SFTP 访问安全策略守卫（默认拒绝 / Fail-Closed）。
 * <p>
 * 核心约束：
 * 1) 保存/导入 SSH 连接器时，强制要求配置非空且合法的 {@code allowedCommandPrefixes}，
 *    禁止通配符、Shell 元字符以及高危解释器/提权命令（如 sh/bash/sudo/python/find/tar 等）；
 * 2) 运行时执行 {@code /exec} 时采用默认拒绝策略：若历史库记录缺少有效白名单一律返回 403；
 *    严格拦截全部 Shell 链式、后台（&）、重定向（>/<）、变量展开（$）、反斜杠与控制字符，并按空白分词精确匹配白名单前缀；
 * 3) SFTP 默认完全关闭（需配置 {@code allowedSftpRoots} 规范化绝对目录白名单），且写入默认关闭（需显式 {@code allowSftpWrite=true}），
 *    同时提供静态路径校验与远端 {@code realpath} 规范路径二次校验以抵御符号链接穿越与敏感文件篡改。
 */
@Component
public class SshAccessPolicy {

    /** 判断是否启用 SSH 主机密钥严格校验（默认开启：未显式设为 false 即视为 true） */
    public boolean isStrictHostKeyCheckingEnabled(ConnectorConfig cfg) {
        return cfg == null || !Boolean.FALSE.equals(cfg.getStrictHostKeyChecking());
    }

    /** 保存/导入 SSH 连接器配置时执行严格前置校验 */
    public void validateConnectorConfig(ConnectorConfig cfg) {
        if (cfg == null) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.CONNECTOR_CONFIG_REQUIRED);
        }
        // 1. 主机密钥严格校验默认开启：开启时强制校验 knownHosts 至少包含一条可解析主机公钥
        if (isStrictHostKeyCheckingEnabled(cfg)) {
            validateKnownHosts(cfg.getKnownHosts(), HttpStatus.BAD_REQUEST);
        }

        // 2. 强制校验命令白名单非空且不含通配符/高危解释器
        parseAndValidateCommandPrefixes(cfg.getAllowedCommandPrefixes(), HttpStatus.BAD_REQUEST, true);

        // 3. 校验 SFTP 目录白名单与写入开关依赖关系
        boolean hasSftpRoots = StringUtils.hasText(cfg.getAllowedSftpRoots());
        if (Boolean.TRUE.equals(cfg.getAllowSftpWrite()) && !hasSftpRoots) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_SFTP_WRITE_REQUIRES_ROOTS);
        }
        if (hasSftpRoots) {
            parseAndValidateSftpRoots(cfg.getAllowedSftpRoots(), HttpStatus.BAD_REQUEST);
        }
    }

    /** 使用 JSch 实际解析校验 knownHosts 文本，确保至少包含一条合法 OpenSSH 主机公钥 */
    public void validateKnownHosts(String knownHosts, HttpStatus errorStatus) {
        if (!StringUtils.hasText(knownHosts)) {
            throw new ConnectorException(errorStatus, ExceptionMessageConstants.SSH_KNOWN_HOSTS_REQUIRED);
        }
        try {
            JSch jsch = new JSch();
            jsch.setKnownHosts(new ByteArrayInputStream(knownHosts.trim().getBytes(StandardCharsets.UTF_8)));
            HostKey[] hostKeys = jsch.getHostKeyRepository().getHostKey();
            if (hostKeys == null || hostKeys.length == 0) {
                throw new ConnectorException(
                        errorStatus,
                        ExceptionMessageConstants.SSH_KNOWN_HOSTS_INVALID_PREFIX + "no valid host keys parsed"
                );
            }
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new ConnectorException(
                    errorStatus,
                    ExceptionMessageConstants.SSH_KNOWN_HOSTS_INVALID_PREFIX + "invalid OpenSSH known_hosts format"
            );
        }
    }

    /** 运行时校验 SSH 执行命令：默认拒绝（白名单为空或非法即 403），禁止 Shell 注入并按 Token 精确匹配白名单 */
    public void enforceCommandPolicy(ConnectorConfig cfg, String command) {
        if (cfg == null || !StringUtils.hasText(cfg.getAllowedCommandPrefixes())) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.SSH_ALLOWLIST_REQUIRED_RUNTIME);
        }
        if (!StringUtils.hasText(command)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_COMMAND_REQUIRED);
        }
        // 拦截所有 ASCII 控制字符（含 \0、\t、\r、\n 等）以及全部 Shell 链式/后台/重定向/展开操作符
        if (containsControlChar(command) || containsBlockedShellToken(command)) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.SSH_CHAINING_BLOCKED);
        }

        // 运行时再次校验白名单条目本身合法性（兜底防御历史库脏数据或绕过保存校验的配置）
        List<List<String>> allowedTokenPrefixes = parseAndValidateCommandPrefixes(
                cfg.getAllowedCommandPrefixes(), HttpStatus.FORBIDDEN, false
        );

        List<String> commandTokens = splitByAsciiSpaces(command.trim());
        if (commandTokens.isEmpty()) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_COMMAND_REQUIRED);
        }

        boolean matched = allowedTokenPrefixes.stream().anyMatch(prefixTokens -> matchesTokenPrefix(commandTokens, prefixTokens));
        if (!matched) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.SSH_COMMAND_NOT_ALLOWED);
        }
    }

    /**
     * 静态校验 SFTP 请求路径（建连前执行）：
     * 1) 未配置 allowedSftpRoots 一律 403 拒绝；
     * 2) 写操作未显式开启 allowSftpWrite=true 一律 403 拒绝；
     * 3) 必须为规范化绝对路径，禁止 .. / ~ / 控制字符 / 反斜杠，且必须位于白名单目录内并避开敏感路径。
     */
    public String validateSftpRequestPath(ConnectorConfig cfg, String rawRemotePath, boolean write) {
        if (!StringUtils.hasText(rawRemotePath)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_REMOTE_PATH_REQUIRED);
        }
        if (cfg == null || !StringUtils.hasText(cfg.getAllowedSftpRoots())) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.SSH_SFTP_DISABLED_NO_ROOTS);
        }
        if (write && !Boolean.TRUE.equals(cfg.getAllowSftpWrite())) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.SSH_SFTP_WRITE_DISABLED);
        }

        List<String> allowedRoots = parseAndValidateSftpRoots(cfg.getAllowedSftpRoots(), HttpStatus.FORBIDDEN);
        String normalized = validateAndNormalizePosixPath(rawRemotePath, HttpStatus.FORBIDDEN);
        assertPathWithinRootsAndSafe(normalized, allowedRoots, write);
        return normalized;
    }

    /**
     * 运行时二次校验远端 {@code sftp.realpath(...)} 解析后的真实规范路径，防止目录内符号链接逃逸到白名单外或敏感位置。
     */
    public void assertCanonicalSftpPathAllowed(ConnectorConfig cfg, String canonicalRemotePath, boolean write) {
        if (cfg == null || !StringUtils.hasText(cfg.getAllowedSftpRoots())) {
            throw new ConnectorException(HttpStatus.FORBIDDEN, ExceptionMessageConstants.SSH_SFTP_DISABLED_NO_ROOTS);
        }
        List<String> allowedRoots = parseAndValidateSftpRoots(cfg.getAllowedSftpRoots(), HttpStatus.FORBIDDEN);
        String normalized = validateAndNormalizePosixPath(canonicalRemotePath, HttpStatus.FORBIDDEN);
        assertPathWithinRootsAndSafe(normalized, allowedRoots, write);
    }

    /** 提取规范化 POSIX 路径的父目录（用于 SFTP 写入新建文件时校验父目录 realpath） */
    public String parentDirectoryOf(String normalizedPath) {
        int lastSlash = normalizedPath.lastIndexOf('/');
        if (lastSlash <= 0) {
            return HttpConstants.SLASH;
        }
        return normalizedPath.substring(0, lastSlash);
    }

    /** 提取规范化 POSIX 路径的文件名段 */
    public String fileNameOf(String normalizedPath) {
        int lastSlash = normalizedPath.lastIndexOf('/');
        return (lastSlash >= 0 && lastSlash < normalizedPath.length() - 1)
                ? normalizedPath.substring(lastSlash + 1)
                : normalizedPath;
    }

    private List<List<String>> parseAndValidateCommandPrefixes(
            String rawPrefixes,
            HttpStatus errorStatus,
            boolean configStage
    ) {
        if (!StringUtils.hasText(rawPrefixes)) {
            throw new ConnectorException(
                    errorStatus,
                    configStage
                            ? ExceptionMessageConstants.SSH_ALLOWLIST_REQUIRED_CONFIG
                            : ExceptionMessageConstants.SSH_ALLOWLIST_REQUIRED_RUNTIME
            );
        }
        String[] entries = rawPrefixes.split(SshRelayConstants.ALLOWLIST_DELIMITER);
        List<List<String>> parsed = new ArrayList<>();
        for (String rawEntry : entries) {
            String trimmed = rawEntry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (containsControlChar(trimmed) || containsBlockedShellToken(trimmed)) {
                throw new ConnectorException(
                        errorStatus,
                        ExceptionMessageConstants.SSH_ALLOWLIST_PREFIX_INVALID_FMT.formatted(trimmed)
                );
            }
            List<String> tokens = splitByAsciiSpaces(trimmed);
            if (tokens.isEmpty()) {
                continue;
            }
            for (String token : tokens) {
                if (!token.matches(SshRelayConstants.SAFE_PREFIX_TOKEN_REGEX)) {
                    throw new ConnectorException(
                            errorStatus,
                            ExceptionMessageConstants.SSH_ALLOWLIST_PREFIX_INVALID_FMT.formatted(trimmed)
                    );
                }
            }
            String executableBase = extractExecutableBasename(tokens.get(0));
            if (SshRelayConstants.FORBIDDEN_COMMAND_EXECUTABLES.contains(executableBase)) {
                throw new ConnectorException(
                        errorStatus,
                        ExceptionMessageConstants.SSH_ALLOWLIST_EXECUTABLE_FORBIDDEN_FMT.formatted(tokens.get(0))
                );
            }
            parsed.add(tokens);
        }
        if (parsed.isEmpty()) {
            throw new ConnectorException(
                    errorStatus,
                    configStage
                            ? ExceptionMessageConstants.SSH_ALLOWLIST_REQUIRED_CONFIG
                            : ExceptionMessageConstants.SSH_ALLOWLIST_REQUIRED_RUNTIME
            );
        }
        return parsed;
    }

    private List<String> parseAndValidateSftpRoots(String rawRoots, HttpStatus errorStatus) {
        String[] entries = rawRoots.split(SshRelayConstants.ALLOWLIST_DELIMITER);
        List<String> roots = new ArrayList<>();
        for (String rawEntry : entries) {
            String trimmed = rawEntry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String normalized = validateAndNormalizePosixPath(trimmed, errorStatus);
            // 禁止放行根目录 "/"、系统关键目录或敏感目录作为 SFTP 白名单根
            if (HttpConstants.SLASH.equals(normalized)
                    || isUnderForbiddenSystemPrefix(normalized)
                    || containsSensitiveSegment(normalized)) {
                throw new ConnectorException(
                        errorStatus,
                        ExceptionMessageConstants.SSH_SFTP_ROOT_INVALID_FMT.formatted(trimmed)
                );
            }
            roots.add(normalized);
        }
        if (roots.isEmpty()) {
            throw new ConnectorException(
                    errorStatus,
                    ExceptionMessageConstants.SSH_SFTP_ROOT_INVALID_FMT.formatted(rawRoots)
            );
        }
        return roots;
    }

    private void assertPathWithinRootsAndSafe(String normalizedPath, List<String> allowedRoots, boolean write) {
        boolean insideAllowedRoot = allowedRoots.stream().anyMatch(root ->
                normalizedPath.equals(root) || normalizedPath.startsWith(root + HttpConstants.SLASH)
        );
        if (!insideAllowedRoot) {
            throw new ConnectorException(
                    HttpStatus.FORBIDDEN,
                    ExceptionMessageConstants.SSH_SFTP_PATH_NOT_ALLOWED_PREFIX + normalizedPath
            );
        }
        if (isUnderForbiddenSystemPrefix(normalizedPath) || containsSensitiveSegment(normalizedPath)) {
            throw new ConnectorException(
                    HttpStatus.FORBIDDEN,
                    ExceptionMessageConstants.SSH_SFTP_PATH_NOT_ALLOWED_PREFIX + normalizedPath
            );
        }
        // 写操作不允许直接覆盖白名单根目录本身
        if (write && allowedRoots.contains(normalizedPath)) {
            throw new ConnectorException(
                    HttpStatus.FORBIDDEN,
                    ExceptionMessageConstants.SSH_SFTP_PATH_NOT_ALLOWED_PREFIX + normalizedPath
            );
        }
    }

    private String validateAndNormalizePosixPath(String rawPath, HttpStatus errorStatus) {
        String trimmed = rawPath == null ? "" : rawPath.trim();
        if (trimmed.isEmpty()
                || !trimmed.startsWith(HttpConstants.SLASH)
                || containsControlChar(trimmed)
                || trimmed.contains("\\")
                || trimmed.contains("~")) {
            throw new ConnectorException(
                    errorStatus,
                    errorStatus == HttpStatus.BAD_REQUEST
                            ? ExceptionMessageConstants.SSH_SFTP_ROOT_INVALID_FMT.formatted(rawPath)
                            : ExceptionMessageConstants.SSH_SFTP_PATH_NOT_ALLOWED_PREFIX + rawPath
            );
        }
        String[] parts = trimmed.split(HttpConstants.SLASH);
        List<String> cleanSegments = new ArrayList<>();
        for (String part : parts) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                throw new ConnectorException(
                        errorStatus,
                        errorStatus == HttpStatus.BAD_REQUEST
                                ? ExceptionMessageConstants.SSH_SFTP_ROOT_INVALID_FMT.formatted(rawPath)
                                : ExceptionMessageConstants.SSH_SFTP_PATH_NOT_ALLOWED_PREFIX + rawPath
                );
            }
            cleanSegments.add(part);
        }
        if (cleanSegments.isEmpty()) {
            return HttpConstants.SLASH;
        }
        return HttpConstants.SLASH + String.join(HttpConstants.SLASH, cleanSegments);
    }

    private boolean isUnderForbiddenSystemPrefix(String normalizedPath) {
        String lower = normalizedPath.toLowerCase(Locale.ROOT);
        for (String forbidden : SshRelayConstants.FORBIDDEN_SFTP_SYSTEM_PREFIXES) {
            if (lower.equals(forbidden) || lower.startsWith(forbidden + HttpConstants.SLASH)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsSensitiveSegment(String normalizedPath) {
        String[] segments = normalizedPath.split(HttpConstants.SLASH);
        for (String seg : segments) {
            if (!seg.isEmpty() && SshRelayConstants.SENSITIVE_SFTP_PATH_SEGMENTS.contains(seg.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private boolean containsControlChar(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private boolean containsBlockedShellToken(String text) {
        for (String blocked : SshRelayConstants.BLOCKED_CHAINING_TOKENS) {
            if (text.contains(blocked)) {
                return true;
            }
        }
        return false;
    }

    private List<String> splitByAsciiSpaces(String text) {
        List<String> tokens = new ArrayList<>();
        int start = -1;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == ' ') {
                if (start >= 0) {
                    tokens.add(text.substring(start, i));
                    start = -1;
                }
            } else if (start < 0) {
                start = i;
            }
        }
        if (start >= 0) {
            tokens.add(text.substring(start));
        }
        return tokens;
    }

    private boolean matchesTokenPrefix(List<String> commandTokens, List<String> prefixTokens) {
        if (commandTokens.size() < prefixTokens.size()) {
            return false;
        }
        for (int i = 0; i < prefixTokens.size(); i++) {
            if (!prefixTokens.get(i).equals(commandTokens.get(i))) {
                return false;
            }
        }
        return true;
    }

    private String extractExecutableBasename(String firstToken) {
        int lastSlash = firstToken.lastIndexOf('/');
        String base = (lastSlash >= 0 && lastSlash < firstToken.length() - 1)
                ? firstToken.substring(lastSlash + 1)
                : firstToken;
        return base.toLowerCase(Locale.ROOT);
    }
}
