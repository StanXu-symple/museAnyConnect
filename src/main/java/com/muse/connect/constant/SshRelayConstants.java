package com.muse.connect.constant;

import java.util.List;
import java.util.Set;

/**
 * SSH / SFTP 中转通道、安全策略、活动记录与响应字段常量类。
 */
public final class SshRelayConstants {

    private SshRelayConstants() {
        throw new UnsupportedOperationException("常量类禁止实例化");
    }

    /** SSH 命令执行通道类型 */
    public static final String CHANNEL_EXEC = "exec";
    /** SFTP 文件传输通道类型 */
    public static final String CHANNEL_SFTP = "sftp";
    /** JSch 严格主机密钥校验配置项名 */
    public static final String CONFIG_STRICT_HOST_KEY_CHECKING = "StrictHostKeyChecking";
    /** JSch 配置启用值 */
    public static final String VALUE_YES = "yes";
    /** JSch 配置关闭值 */
    public static final String VALUE_NO = "no";
    /** JSch 内存私钥标识前缀 */
    public static final String IDENTITY_NAME_PREFIX = "muse-key-";

    /** SSH 连通性测试命令 */
    public static final String TEST_COMMAND = "echo muse-ssh-ok";
    /** 命令与目录白名单分隔符 */
    public static final String ALLOWLIST_DELIMITER = ",";
    /** 命令前缀安全字符校验正则（仅允许字母、数字及常见路径/参数符号，禁止通配符与 Shell 元字符） */
    public static final String SAFE_PREFIX_TOKEN_REGEX = "^[a-zA-Z0-9._/@:+-]+$";
    /** 禁止在 SSH 命令中出现的全部 Shell 链式、后台、重定向、变量展开与转义操作符 */
    public static final List<String> BLOCKED_CHAINING_TOKENS = List.of(
            ";", "&&", "||", "|", "&", "`", "$", ">", "<", "\\", "\n", "\r", "\t", "\0"
    );
    /**
     * 禁止写入 allowedCommandPrefixes 首词的高危 Shell、提权、脚本解释器与可任意执行子命令的二进制名
     * （按小写基名匹配，防止 /bin/bash、/usr/bin/python3 等通过绝对路径绕过）。
     */
    public static final Set<String> FORBIDDEN_COMMAND_EXECUTABLES = Set.of(
            "sh", "bash", "zsh", "dash", "csh", "tcsh", "ksh", "fish", "ash", "busybox",
            "sudo", "su", "doas", "pkexec", "chroot", "nsenter",
            "eval", "exec", "env", "xargs", "nohup", "setsid", "timeout", "nice",
            "python", "python2", "python3", "perl", "ruby", "php", "node", "deno", "lua",
            "awk", "gawk", "mawk", "nawk", "sed", "find", "tar",
            "nc", "ncat", "netcat", "socat", "ssh", "scp", "sftp",
            "dd", "vi", "vim", "ed", "crontab", "at"
    );
    /** 禁止作为 SFTP 白名单根目录或 SFTP 写入目标的系统关键目录前缀 */
    public static final List<String> FORBIDDEN_SFTP_SYSTEM_PREFIXES = List.of(
            "/etc", "/root", "/proc", "/sys", "/dev", "/boot",
            "/bin", "/sbin", "/usr", "/lib", "/lib64", "/var/spool/cron"
    );
    /** 禁止 SFTP 写入（及防止凭据/启动脚本被篡改）的敏感路径段名称（小写匹配） */
    public static final Set<String> SENSITIVE_SFTP_PATH_SEGMENTS = Set.of(
            ".ssh", ".bashrc", ".bash_profile", ".bash_login", ".bash_logout",
            ".profile", ".zshrc", ".zprofile", ".zshenv", ".gnupg", ".aws", ".kube", ".git"
    );

    /** 响应字段：远程文件路径 */
    public static final String FIELD_REMOTE_PATH = "remotePath";
    /** 响应字段：已读取字节数 */
    public static final String FIELD_BYTES_READ = "bytesRead";
    /** 响应字段：已写入字节数 */
    public static final String FIELD_BYTES_WRITTEN = "bytesWritten";
    /** 响应字段：文件内容 */
    public static final String FIELD_CONTENT = "content";
    /** 响应字段：是否追加模式 */
    public static final String FIELD_APPEND = "append";
    /** 响应字段：命令退出码 */
    public static final String FIELD_EXIT_CODE = "exitCode";
    /** 响应字段：标准输出 */
    public static final String FIELD_STDOUT = "stdout";
    /** 响应字段：标准错误输出 */
    public static final String FIELD_STDERR = "stderr";

    /** 活动流水动作名：SFTP 读取（不记录完整远程路径以防敏感路径泄漏） */
    public static final String ACTION_SFTP_READ = "sftp:read";
    /** 活动流水动作名：SFTP 写入（不记录完整远程路径以防敏感路径泄漏） */
    public static final String ACTION_SFTP_WRITE = "sftp:write";
    /** 活动流水动作前缀：SFTP 读取 */
    public static final String ACTION_SFTP_READ_PREFIX = "sftp:read ";
    /** 活动流水动作前缀：SFTP 写入 */
    public static final String ACTION_SFTP_WRITE_PREFIX = "sftp:write ";
    /** 活动流水动作前缀：SSH 命令执行（仅附带脱敏后的首词命令名，不记录完整参数） */
    public static final String ACTION_EXEC_PREFIX = "exec: ";
    /** 活动流水摘要前缀：字节数 */
    public static final String SUMMARY_BYTES_PREFIX = "bytes=";
    /** 活动流水摘要前缀：退出码 */
    public static final String SUMMARY_EXIT_PREFIX = "exit=";
}
