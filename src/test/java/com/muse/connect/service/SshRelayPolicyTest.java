package com.muse.connect.service;

import com.muse.connect.config.AppProperties;
import com.muse.connect.model.ConnectorConfig;
import com.muse.connect.repository.RelayActivityBuffer;
import com.muse.connect.security.SshAccessPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SSH 命令白名单与 SFTP 访问策略单元测试（方案二：默认拒绝 + Shell 注入拦截 + SFTP 路径白名单与默认禁写）。
 */
class SshRelayPolicyTest {

    private static final String SAMPLE_KNOWN_HOST =
            "127.0.0.1 ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";

    private final SshAccessPolicy policy = new SshAccessPolicy();
    private final SshRelayService service = new SshRelayService(
            null, new AppProperties(), new RelayActivityBuffer(new AppProperties()), policy
    );

    @Test
    void enforcesStrictHostKeyCheckingByDefaultAndValidatesKnownHosts() {
        // 未显式设置 strictHostKeyChecking 时默认视为开启（true）
        ConnectorConfig defaultCfg = new ConnectorConfig();
        defaultCfg.setAllowedCommandPrefixes("ls,uptime");
        assertThat(policy.isStrictHostKeyCheckingEnabled(defaultCfg)).isTrue();

        // 默认开启时缺少 knownHosts 必须报 400
        assertThatThrownBy(() -> policy.validateConnectorConfig(defaultCfg))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST))
                .hasMessageContaining("knownHosts");

        // 格式非法的 knownHosts 必须报 400
        defaultCfg.setKnownHosts("not-a-valid-known-hosts-line");
        assertThatThrownBy(() -> policy.validateConnectorConfig(defaultCfg))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));

        // 合法 OpenSSH known_hosts 公钥行通过校验
        defaultCfg.setKnownHosts(SAMPLE_KNOWN_HOST);
        assertThatCode(() -> policy.validateConnectorConfig(defaultCfg)).doesNotThrowAnyException();

        // 显式关闭 strictHostKeyChecking=false 时允许省略 knownHosts
        ConnectorConfig optOutCfg = new ConnectorConfig();
        optOutCfg.setStrictHostKeyChecking(false);
        optOutCfg.setAllowedCommandPrefixes("ls,uptime");
        assertThat(policy.isStrictHostKeyCheckingEnabled(optOutCfg)).isFalse();
        assertThatCode(() -> policy.validateConnectorConfig(optOutCfg)).doesNotThrowAnyException();
    }

    @Test
    void defaultsToDenyWhenAllowlistIsBlankOrEmpty() {
        ConnectorConfig emptyCfg = new ConnectorConfig();
        assertThatThrownBy(() -> service.enforceCommandPolicy(emptyCfg, "ls"))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));

        emptyCfg.setAllowedCommandPrefixes(" , , ");
        assertThatThrownBy(() -> service.enforceCommandPolicy(emptyCfg, "uname -a"))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));

        // 保存配置阶段同样必须拒绝空白名单
        assertThatThrownBy(() -> policy.validateConnectorConfig(emptyCfg))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
    }

    @Test
    void allowsSafeCommandsMatchingTokenPrefixesAndBlocksAllShellInjections() {
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setKnownHosts(SAMPLE_KNOWN_HOST);
        cfg.setAllowedCommandPrefixes("ls, uname, docker ps");

        assertThatCode(() -> policy.validateConnectorConfig(cfg)).doesNotThrowAnyException();
        assertThatCode(() -> service.enforceCommandPolicy(cfg, "ls -la /tmp")).doesNotThrowAnyException();
        assertThatCode(() -> service.enforceCommandPolicy(cfg, "uname")).doesNotThrowAnyException();
        assertThatCode(() -> service.enforceCommandPolicy(cfg, "docker ps -a")).doesNotThrowAnyException();

        // 非白名单命令或前缀粘连（lsof 不得命中 ls、docker run 不得命中 docker ps）
        for (String blocked : new String[]{"rm -rf /", "lsof -i", "docker run alpine", "docker exec c1 sh"}) {
            assertThatThrownBy(() -> service.enforceCommandPolicy(cfg, blocked))
                    .as("预期拒绝未授权命令: %s", blocked)
                    .isInstanceOf(ConnectorException.class)
                    .hasMessageContaining("allowedCommandPrefixes");
        }

        // 拦截全部 Shell 链式、后台(&)、重定向(>/<)、变量展开($)、反引号、反斜杠与控制字符
        for (String injected : new String[]{
                "ls && id",
                "ls; whoami",
                "ls || id",
                "ls | cat",
                "ls & id",
                "ls > /tmp/pwn",
                "ls >> ~/.bashrc",
                "ls < /etc/passwd",
                "ls $(id)",
                "ls $HOME",
                "ls `id`",
                "ls \\\nid",
                "ls\tid",
                "ls\nid",
                "ls\0id"
        }) {
            assertThatThrownBy(() -> service.enforceCommandPolicy(cfg, injected))
                    .as("预期拦截 Shell 注入命令: %s", injected)
                    .isInstanceOf(ConnectorException.class)
                    .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        }
    }

    @Test
    void rejectsDangerousExecutablesAndWildcardsInAllowlistConfig() {
        for (String badPrefix : new String[]{
                "*",
                "ls*",
                "sh",
                "/bin/bash",
                "/usr/bin/python3",
                "sudo",
                "find",
                "awk",
                "tar",
                "nc",
                "ls;id"
        }) {
            ConnectorConfig cfg = new ConnectorConfig();
            cfg.setKnownHosts(SAMPLE_KNOWN_HOST);
            cfg.setAllowedCommandPrefixes(badPrefix);
            assertThatThrownBy(() -> policy.validateConnectorConfig(cfg))
                    .as("预期保存校验拒绝高危/非法白名单前缀: %s", badPrefix)
                    .isInstanceOf(ConnectorException.class)
                    .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));

            // 即使绕过保存校验写入历史库，运行时同样必须拒绝
            assertThatThrownBy(() -> service.enforceCommandPolicy(cfg, badPrefix))
                    .isInstanceOf(ConnectorException.class)
                    .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        }
    }

    @Test
    void enforcesSftpDefaultDenyRootAllowlistWriteToggleAndCanonicalCheck() {
        ConnectorConfig cfg = new ConnectorConfig();
        cfg.setKnownHosts(SAMPLE_KNOWN_HOST);
        cfg.setAllowedCommandPrefixes("ls,uptime");

        // 1. 未配置 allowedSftpRoots 时，SFTP 读写均默认拒绝
        assertThatThrownBy(() -> policy.validateSftpRequestPath(cfg, "/var/log/app/test.log", false))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        assertThatThrownBy(() -> policy.validateSftpRequestPath(cfg, "/var/log/app/test.log", true))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));

        // 2. 开启 allowSftpWrite 但未配置 allowedSftpRoots 时保存校验必须报错
        cfg.setAllowSftpWrite(true);
        assertThatThrownBy(() -> policy.validateConnectorConfig(cfg))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));

        // 3. 非法 SFTP 根目录（/、/etc、/root、.ssh、相对路径、..）保存校验必须拒绝
        cfg.setAllowSftpWrite(false);
        for (String badRoot : new String[]{"/", "/etc", "/etc/nginx", "/root", "/home/deploy/.ssh", "var/log", "/opt/../etc"}) {
            cfg.setAllowedSftpRoots(badRoot);
            assertThatThrownBy(() -> policy.validateConnectorConfig(cfg))
                    .as("预期拒绝非法 SFTP 白名单目录: %s", badRoot)
                    .isInstanceOf(ConnectorException.class)
                    .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.BAD_REQUEST));
        }

        // 4. 合法 SFTP 根目录（只读模式）：允许目录内读取，禁止越界、禁止写入、禁止敏感路径
        cfg.setAllowedSftpRoots("/var/log/app, /opt/muse/work/");
        cfg.setAllowSftpWrite(false);
        assertThatCode(() -> policy.validateConnectorConfig(cfg)).doesNotThrowAnyException();

        assertThat(policy.validateSftpRequestPath(cfg, "/var/log/app/service.log", false))
                .isEqualTo("/var/log/app/service.log");
        assertThatThrownBy(() -> policy.validateSftpRequestPath(cfg, "/var/log/app/service.log", true))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));

        // 5. 显式开启写入后允许目录内普通文件，但严禁越界、目录穿越、敏感段(.ssh/.bashrc)与根目录本身
        cfg.setAllowSftpWrite(true);
        assertThat(policy.validateSftpRequestPath(cfg, "/opt/muse/work/note.txt", true))
                .isEqualTo("/opt/muse/work/note.txt");

        for (String badTarget : new String[]{
                "/etc/passwd",
                "/opt/muse/work-other/a.txt",
                "/opt/muse/work/../secret.txt",
                "/opt/muse/work/.ssh/authorized_keys",
                "/opt/muse/work/.bashrc",
                "/opt/muse/work",
                "~/a.txt"
        }) {
            assertThatThrownBy(() -> policy.validateSftpRequestPath(cfg, badTarget, true))
                    .as("预期拦截非法 SFTP 目标路径: %s", badTarget)
                    .isInstanceOf(ConnectorException.class)
                    .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
        }

        // 6. 远端 realpath 规范路径二次校验：若目录内符号链接指向 /etc/shadow，必须返回 403 阻断
        assertThatThrownBy(() -> policy.assertCanonicalSftpPathAllowed(cfg, "/etc/shadow", false))
                .isInstanceOf(ConnectorException.class)
                .satisfies(ex -> assertThat(((ConnectorException) ex).getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void summarizesSshCommandActionWithoutExposingArguments() {
        assertThat(service.summarizeCommandAction("ls -la /opt/secret/token.txt")).isEqualTo("ls");
        assertThat(service.summarizeCommandAction("/usr/bin/docker ps -a")).isEqualTo("docker");
        assertThat(service.summarizeCommandAction("uptime")).isEqualTo("uptime");
        assertThat(service.summarizeCommandAction("   ")).isEmpty();
    }

    @Test
    void classifiesSshExceptionsWithoutLeakingInternalHostOrPaths() {
        assertThat(service.classifySshError(new RuntimeException("UnknownHostKey: 10.0.0.8. RSA key fingerprint is ...")))
                .isEqualTo("host key verification failed");
        assertThat(service.classifySshError(new RuntimeException("Auth fail for user root@10.0.0.8")))
                .isEqualTo("authentication failed");
        assertThat(service.classifySshError(new RuntimeException("SSH command timed out after 5000ms")))
                .isEqualTo("operation timed out");
        assertThat(service.classifySshError(new java.net.ConnectException("Connection refused: 10.0.0.8:22")))
                .isEqualTo("connection failed");
        assertThat(service.classifySshError(new RuntimeException("Permission denied on /home/secret/file")))
                .isEqualTo("remote channel or file access error");
    }
}
