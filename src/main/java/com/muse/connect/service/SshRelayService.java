package com.muse.connect.service;

import com.jcraft.jsch.ChannelExec;
import com.jcraft.jsch.ChannelSftp;
import com.jcraft.jsch.JSch;
import com.jcraft.jsch.Session;
import com.jcraft.jsch.SftpException;
import com.muse.connect.config.AppProperties;
import com.muse.connect.constant.ExceptionMessageConstants;
import com.muse.connect.constant.HttpConstants;
import com.muse.connect.constant.LogMessageConstants;
import com.muse.connect.constant.RouteConstants;
import com.muse.connect.constant.SshRelayConstants;
import com.muse.connect.model.AuthMode;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.model.ConnectorProfile;
import com.muse.connect.model.ConnectorType;
import com.muse.connect.model.RelayResponse;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.SshAccessPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

@Service
public class SshRelayService {

    private static final Logger log = LoggerFactory.getLogger(SshRelayService.class);

    private static final int DEFAULT_SSH_PORT = 22;
    private static final int MAX_OUTPUT_BYTES = 512 * 1024;

    private final ConnectorService connectorService;
    private final AppProperties properties;
    private final RelayActivityBuffer activityBuffer;
    private final SshAccessPolicy sshAccessPolicy;

    public SshRelayService(
            ConnectorService connectorService,
            AppProperties properties,
            RelayActivityBuffer activityBuffer,
            SshAccessPolicy sshAccessPolicy
    ) {
        this.connectorService = connectorService;
        this.properties = properties;
        this.activityBuffer = activityBuffer;
        this.sshAccessPolicy = sshAccessPolicy;
    }

    public RelayResponse exec(String profileId, String command, Integer timeoutMsOverride) {
        if (!StringUtils.hasText(command)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_COMMAND_REQUIRED);
        }
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.SSH);
        return executeCommand(profile, command.trim(), timeoutMsOverride, true);
    }

    public RelayResponse test(ConnectorProfile profile) {
        return executeCommand(profile, SshRelayConstants.TEST_COMMAND, 8000, false);
    }

    public RelayResponse sftpRead(String profileId, String remotePath, Integer maxBytes) {
        if (!StringUtils.hasText(remotePath)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_REMOTE_PATH_REQUIRED);
        }
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.SSH);
        // 建连前先做静态路径与 SFTP 目录白名单校验（默认拒绝）
        String normalizedPath = sshAccessPolicy.validateSftpRequestPath(profile.getConfig(), remotePath, false);
        long start = System.currentTimeMillis();
        int limit = (maxBytes != null && maxBytes > 0) ? Math.min(maxBytes, MAX_OUTPUT_BYTES) : 65536;

        Session session = null;
        ChannelSftp sftp = null;
        try {
            int timeoutMs = resolveTimeout(profile.getConfig(), null);
            session = openSession(profile, timeoutMs);
            sftp = (ChannelSftp) session.openChannel(SshRelayConstants.CHANNEL_SFTP);
            sftp.connect(timeoutMs);

            // 解析远端真实路径并再次校验，防止目录内符号链接逃逸到白名单外
            String canonicalPath = sftp.realpath(normalizedPath);
            sshAccessPolicy.assertCanonicalSftpPathAllowed(profile.getConfig(), canonicalPath, false);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = sftp.get(canonicalPath)) {
                byte[] buf = new byte[4096];
                int total = 0;
                int read;
                while (total < limit && (read = in.read(buf, 0, Math.min(buf.length, limit - total))) != -1) {
                    out.write(buf, 0, read);
                    total += read;
                }
            }
            long durationMs = System.currentTimeMillis() - start;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(SshRelayConstants.FIELD_REMOTE_PATH, canonicalPath);
            data.put(SshRelayConstants.FIELD_BYTES_READ, out.size());
            data.put(SshRelayConstants.FIELD_CONTENT, out.toString(StandardCharsets.UTF_8));
            activityBuffer.record(
                    profileId, ConnectorType.SSH,
                    SshRelayConstants.ACTION_SFTP_READ,
                    true, 200, durationMs,
                    SshRelayConstants.SUMMARY_BYTES_PREFIX + out.size()
            );
            return RelayResponse.ok(profileId, ConnectorType.SSH, 200, durationMs, data);
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            String safeReason = classifySshError(ex);
            log.warn(LogMessageConstants.SSH_RELAY_TRANSPORT_WARN, profileId, SshRelayConstants.ACTION_SFTP_READ, ex.getMessage());
            activityBuffer.record(
                    profileId, ConnectorType.SSH,
                    SshRelayConstants.ACTION_SFTP_READ,
                    false, 502, durationMs, safeReason
            );
            return RelayResponse.fail(profileId, ConnectorType.SSH, 502, durationMs,
                    ExceptionMessageConstants.SSH_SFTP_READ_FAILED_PREFIX + safeReason, null);
        } finally {
            if (sftp != null && sftp.isConnected()) {
                sftp.disconnect();
            }
            if (session != null && session.isConnected()) {
                session.disconnect();
            }
        }
    }

    public RelayResponse sftpWrite(String profileId, String remotePath, String content, boolean append) {
        if (!StringUtils.hasText(remotePath)) {
            throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_REMOTE_PATH_REQUIRED);
        }
        ConnectorProfile profile = connectorService.getEnabledProfile(profileId, ConnectorType.SSH);
        // 建连前先校验 SFTP 写入开关（默认关闭）与绝对目录白名单
        String normalizedPath = sshAccessPolicy.validateSftpRequestPath(profile.getConfig(), remotePath, true);
        long start = System.currentTimeMillis();
        byte[] bytes = (content != null ? content : RouteConstants.EMPTY).getBytes(StandardCharsets.UTF_8);

        Session session = null;
        ChannelSftp sftp = null;
        try {
            int timeoutMs = resolveTimeout(profile.getConfig(), null);
            session = openSession(profile, timeoutMs);
            sftp = (ChannelSftp) session.openChannel(SshRelayConstants.CHANNEL_SFTP);
            sftp.connect(timeoutMs);

            // 校验父目录（及已存在目标文件）的远端真实路径，阻断符号链接覆写白名单外或敏感文件
            String parentDir = sshAccessPolicy.parentDirectoryOf(normalizedPath);
            String canonicalParent = sftp.realpath(parentDir);
            String canonicalTarget = (HttpConstants.SLASH.equals(canonicalParent) ? RouteConstants.EMPTY : canonicalParent)
                    + HttpConstants.SLASH + sshAccessPolicy.fileNameOf(normalizedPath);
            sshAccessPolicy.assertCanonicalSftpPathAllowed(profile.getConfig(), canonicalTarget, true);
            try {
                String existingReal = sftp.realpath(canonicalTarget);
                sshAccessPolicy.assertCanonicalSftpPathAllowed(profile.getConfig(), existingReal, true);
                canonicalTarget = existingReal;
            } catch (SftpException ignored) {
                // 目标文件尚不存在，将在已通过校验的 canonicalParent 下新建
            }

            sftp.put(new ByteArrayInputStream(bytes), canonicalTarget, append ? ChannelSftp.APPEND : ChannelSftp.OVERWRITE);
            long durationMs = System.currentTimeMillis() - start;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(SshRelayConstants.FIELD_REMOTE_PATH, canonicalTarget);
            data.put(SshRelayConstants.FIELD_BYTES_WRITTEN, bytes.length);
            data.put(SshRelayConstants.FIELD_APPEND, append);
            activityBuffer.record(
                    profileId, ConnectorType.SSH,
                    SshRelayConstants.ACTION_SFTP_WRITE,
                    true, 200, durationMs,
                    SshRelayConstants.SUMMARY_BYTES_PREFIX + bytes.length
            );
            return RelayResponse.ok(profileId, ConnectorType.SSH, 200, durationMs, data);
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            String safeReason = classifySshError(ex);
            log.warn(LogMessageConstants.SSH_RELAY_TRANSPORT_WARN, profileId, SshRelayConstants.ACTION_SFTP_WRITE, ex.getMessage());
            activityBuffer.record(
                    profileId, ConnectorType.SSH,
                    SshRelayConstants.ACTION_SFTP_WRITE,
                    false, 502, durationMs, safeReason
            );
            return RelayResponse.fail(profileId, ConnectorType.SSH, 502, durationMs,
                    ExceptionMessageConstants.SSH_SFTP_WRITE_FAILED_PREFIX + safeReason, null);
        } finally {
            if (sftp != null && sftp.isConnected()) {
                sftp.disconnect();
            }
            if (session != null && session.isConnected()) {
                session.disconnect();
            }
        }
    }

    private RelayResponse executeCommand(
            ConnectorProfile profile,
            String command,
            Integer timeoutMsOverride,
            boolean enforceAllowlist
    ) {
        if (enforceAllowlist) {
            enforceCommandPolicy(profile.getConfig(), command);
        }

        long start = System.currentTimeMillis();
        int timeoutMs = resolveTimeout(profile.getConfig(), timeoutMsOverride);
        Session session = null;
        ChannelExec channel = null;

        try {
            session = openSession(profile, timeoutMs);
            channel = (ChannelExec) session.openChannel(SshRelayConstants.CHANNEL_EXEC);
            channel.setCommand(command);
            channel.setInputStream(null);

            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            InputStream in = channel.getInputStream();
            InputStream err = channel.getErrStream();

            channel.connect(timeoutMs);

            byte[] buf = new byte[2048];
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                drainStream(in, stdout, buf);
                drainStream(err, stderr, buf);
                if (channel.isClosed()) {
                    if (in.available() > 0 || err.available() > 0) {
                        continue;
                    }
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    throw new IllegalStateException(ExceptionMessageConstants.SSH_COMMAND_TIMEOUT_FMT.formatted(timeoutMs));
                }
                Thread.sleep(25);
            }

            int exitCode = channel.getExitStatus();
            long durationMs = System.currentTimeMillis() - start;
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(SshRelayConstants.FIELD_EXIT_CODE, exitCode);
            data.put(SshRelayConstants.FIELD_STDOUT, stdout.toString(StandardCharsets.UTF_8));
            data.put(SshRelayConstants.FIELD_STDERR, stderr.toString(StandardCharsets.UTF_8));

            boolean ok = exitCode == 0;
            String redactedAction = SshRelayConstants.ACTION_EXEC_PREFIX + summarizeCommandAction(command);
            activityBuffer.record(
                    profile.getId(), ConnectorType.SSH,
                    redactedAction,
                    ok, ok ? 200 : 500, durationMs,
                    SshRelayConstants.SUMMARY_EXIT_PREFIX + exitCode
            );
            return ok
                    ? RelayResponse.ok(profile.getId(), ConnectorType.SSH, 200, durationMs, data)
                    : RelayResponse.fail(profile.getId(), ConnectorType.SSH, 500, durationMs,
                    ExceptionMessageConstants.SSH_COMMAND_EXIT_PREFIX + exitCode, data);
        } catch (ConnectorException ex) {
            throw ex;
        } catch (Exception ex) {
            long durationMs = System.currentTimeMillis() - start;
            String redactedAction = SshRelayConstants.ACTION_EXEC_PREFIX + summarizeCommandAction(command);
            String safeReason = classifySshError(ex);
            log.warn(LogMessageConstants.SSH_RELAY_TRANSPORT_WARN, profile.getId(), redactedAction, ex.getMessage());
            activityBuffer.record(
                    profile.getId(), ConnectorType.SSH,
                    redactedAction,
                    false, 502, durationMs, safeReason
            );
            return RelayResponse.fail(profile.getId(), ConnectorType.SSH, 502, durationMs,
                    ExceptionMessageConstants.SSH_EXEC_FAILED_PREFIX + safeReason, null);
        } finally {
            if (channel != null && channel.isConnected()) {
                channel.disconnect();
            }
            if (session != null && session.isConnected()) {
                session.disconnect();
            }
        }
    }

    private Session openSession(ConnectorProfile profile, int timeoutMs) throws Exception {
        ConnectorConfig cfg = profile.getConfig();
        JSch jsch = new JSch();
        if (profile.getAuthMode() == AuthMode.PRIVATE_KEY) {
            if (!StringUtils.hasText(cfg.getPrivateKey())) {
                throw new ConnectorException(HttpStatus.BAD_REQUEST, ExceptionMessageConstants.SSH_PRIVATE_KEY_MISSING);
            }
            byte[] prvKey = cfg.getPrivateKey().getBytes(StandardCharsets.UTF_8);
            byte[] passphrase = StringUtils.hasText(cfg.getPassphrase())
                    ? cfg.getPassphrase().getBytes(StandardCharsets.UTF_8)
                    : null;
            jsch.addIdentity(SshRelayConstants.IDENTITY_NAME_PREFIX + profile.getId(), prvKey, null, passphrase);
        }

        int port = (cfg.getPort() != null && cfg.getPort() > 0) ? cfg.getPort() : DEFAULT_SSH_PORT;
        Session session = jsch.getSession(cfg.getUsername(), cfg.getHost(), port);
        if (profile.getAuthMode() == AuthMode.PASSWORD) {
            session.setPassword(cfg.getPassword());
        }

        Properties sshProps = new Properties();
        boolean strict = sshAccessPolicy.isStrictHostKeyCheckingEnabled(cfg);
        if (strict) {
            // 默认启用 StrictHostKeyChecking=yes，并强制加载该连接器绑定的 OpenSSH known_hosts 公钥
            sshAccessPolicy.validateKnownHosts(cfg.getKnownHosts(), HttpStatus.BAD_REQUEST);
            jsch.setKnownHosts(new ByteArrayInputStream(cfg.getKnownHosts().trim().getBytes(StandardCharsets.UTF_8)));
        }
        sshProps.put(
                SshRelayConstants.CONFIG_STRICT_HOST_KEY_CHECKING,
                strict ? SshRelayConstants.VALUE_YES : SshRelayConstants.VALUE_NO
        );
        session.setConfig(sshProps);
        session.setTimeout(timeoutMs);
        session.connect(timeoutMs);
        return session;
    }

    void enforceCommandPolicy(ConnectorConfig cfg, String command) {
        sshAccessPolicy.enforceCommandPolicy(cfg, command);
    }

    /** 将底层 JSch / 网络异常映射为固定安全分类文案，绝不把主机 IP、路径或底层异常消息直接暴露给调用方 */
    String classifySshError(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof SocketTimeoutException) {
                return ExceptionMessageConstants.SAFE_ERR_SSH_TIMEOUT;
            }
            if (cursor instanceof ConnectException || cursor instanceof UnknownHostException) {
                return ExceptionMessageConstants.SAFE_ERR_SSH_CONNECT;
            }
            String msg = cursor.getMessage();
            if (StringUtils.hasText(msg)) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("timed out") || lower.contains("timeout")) {
                    return ExceptionMessageConstants.SAFE_ERR_SSH_TIMEOUT;
                }
                if (lower.contains("hostkey") || lower.contains("host key") || lower.contains("unknownhostkey")) {
                    return ExceptionMessageConstants.SAFE_ERR_SSH_HOST_KEY;
                }
                if (lower.contains("auth fail") || lower.contains("auth cancel") || lower.contains("userauth")) {
                    return ExceptionMessageConstants.SAFE_ERR_SSH_AUTH;
                }
            }
            cursor = (cursor.getCause() == cursor) ? null : cursor.getCause();
        }
        return ExceptionMessageConstants.SAFE_ERR_SSH_REMOTE;
    }

    /** 仅提取 SSH 命令首词用于活动流水摘要，避免完整参数/路径/敏感词落入共享内存缓冲区 */
    String summarizeCommandAction(String command) {
        if (!StringUtils.hasText(command)) {
            return RouteConstants.EMPTY;
        }
        String trimmed = command.trim();
        int spaceIdx = trimmed.indexOf(' ');
        String firstToken = spaceIdx > 0 ? trimmed.substring(0, spaceIdx) : trimmed;
        int slashIdx = firstToken.lastIndexOf('/');
        return (slashIdx >= 0 && slashIdx < firstToken.length() - 1)
                ? firstToken.substring(slashIdx + 1)
                : firstToken;
    }

    private int resolveTimeout(ConnectorConfig cfg, Integer override) {
        if (override != null && override > 0) {
            return Math.min(override, 120_000);
        }
        if (cfg.getTimeoutMs() != null && cfg.getTimeoutMs() > 0) {
            return cfg.getTimeoutMs();
        }
        return properties.getDefaultTimeoutMs();
    }

    private void drainStream(InputStream in, ByteArrayOutputStream out, byte[] buf) throws Exception {
        while (in.available() > 0) {
            int n = in.read(buf, 0, buf.length);
            if (n < 0) {
                break;
            }
            if (out.size() < MAX_OUTPUT_BYTES) {
                int writable = Math.min(n, MAX_OUTPUT_BYTES - out.size());
                out.write(buf, 0, writable);
            }
        }
    }
}
