package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"net"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/gotd/td/telegram/dcs"
	"golang.org/x/net/proxy"
)

// validateServerProxyURL 校验运维通过环境变量 TG_BRIDGE_PROXY_URL 配置的静态出站代理地址：
// 1) 留空返回 nil 表示直连；
// 2) 非空时仅允许 http/https/socks5/socks5h，必须显式包含合法端口且不含路径/查询参数；
// 3) 禁止指向云元数据域名或链路本地段（169.254.0.0/16、fe80::/10）。
func validateServerProxyURL(raw string) (*url.URL, error) {
	trimmed := strings.TrimSpace(raw)
	if trimmed == "" {
		return nil, nil
	}
	u, err := url.Parse(trimmed)
	if err != nil {
		return nil, fmt.Errorf("TG_BRIDGE_PROXY_URL 解析失败: %w", err)
	}
	scheme := strings.ToLower(strings.TrimSpace(u.Scheme))
	switch scheme {
	case "http", "https", "socks5", "socks5h":
	default:
		return nil, fmt.Errorf("TG_BRIDGE_PROXY_URL 协议不支持: %q（仅支持 http/https/socks5/socks5h）", scheme)
	}
	host := strings.TrimSpace(u.Hostname())
	portStr := strings.TrimSpace(u.Port())
	if host == "" || portStr == "" {
		return nil, fmt.Errorf("TG_BRIDGE_PROXY_URL 必须包含合法主机与端口: %q", trimmed)
	}
	portNum, err := strconv.Atoi(portStr)
	if err != nil || portNum < 1 || portNum > 65535 {
		return nil, fmt.Errorf("TG_BRIDGE_PROXY_URL 端口非法: %q", portStr)
	}
	if (u.Path != "" && u.Path != "/") || u.RawQuery != "" || u.Fragment != "" {
		return nil, fmt.Errorf("TG_BRIDGE_PROXY_URL 不允许携带路径、查询参数或片段: %q", trimmed)
	}
	if isCloudMetadataOrLinkLocalHost(host) {
		return nil, fmt.Errorf("TG_BRIDGE_PROXY_URL 禁止指向云元数据或链路本地地址: %q", host)
	}
	return u, nil
}

func isCloudMetadataOrLinkLocalHost(host string) bool {
	lower := strings.ToLower(strings.TrimSuffix(strings.TrimSpace(host), "."))
	if lower == "metadata.google.internal" || lower == "metadata.goog" {
		return true
	}
	ip := net.ParseIP(lower)
	if ip == nil {
		return false
	}
	if ip4 := ip.To4(); ip4 != nil {
		return ip4[0] == 169 && ip4[1] == 254
	}
	return ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast()
}

// buildResolver 构造 gotd/td 使用的 MTProto 网络解析器：
// 严格禁止请求体通过 proxyHost / proxyPort 指定任意代理，仅读取运维静态配置的环境变量 TG_BRIDGE_PROXY_URL。
func buildResolver(requestProxyHost string, requestProxyPort int) (dcs.Resolver, error) {
	if strings.TrimSpace(requestProxyHost) != "" || requestProxyPort > 0 {
		return nil, errors.New("禁止通过请求体自定义代理地址（proxyHost/proxyPort），请由运维在服务端配置 TG_BRIDGE_PROXY_URL")
	}
	u, err := validateServerProxyURL(os.Getenv("TG_BRIDGE_PROXY_URL"))
	if err != nil {
		return nil, err
	}
	if u == nil {
		return nil, nil
	}
	return buildResolverFromURL(u)
}

func buildResolverFromURL(u *url.URL) (dcs.Resolver, error) {
	scheme := strings.ToLower(strings.TrimSpace(u.Scheme))
	switch scheme {
	case "socks5", "socks5h":
		dialer, err := proxy.FromURL(u, &net.Dialer{Timeout: 15 * time.Second, KeepAlive: 30 * time.Second})
		if err != nil {
			return nil, fmt.Errorf("初始化 SOCKS5 代理失败: %w", err)
		}
		ctxDialer, ok := dialer.(proxy.ContextDialer)
		if !ok {
			return nil, fmt.Errorf("SOCKS5 代理拨号器不支持上下文超时控制")
		}
		return dcs.Plain(dcs.PlainOptions{
			Dial: ctxDialer.DialContext,
		}), nil

	case "http", "https":
		return dcs.Plain(dcs.PlainOptions{
			Dial: newHTTPConnectDialer(u),
		}), nil

	default:
		return nil, fmt.Errorf("不支持的代理协议: %s（仅支持 http / socks5）", scheme)
	}
}

// newHTTPConnectDialer 构造通过 HTTP CONNECT 隧道转发 MTProto TCP 流量的拨号函数。
func newHTTPConnectDialer(proxyURL *url.URL) func(ctx context.Context, network, addr string) (net.Conn, error) {
	baseDialer := &net.Dialer{
		Timeout:   15 * time.Second,
		KeepAlive: 30 * time.Second,
	}
	proxyAddr := proxyURL.Host
	var authHeader string
	if proxyURL.User != nil {
		password, _ := proxyURL.User.Password()
		cred := proxyURL.User.Username() + ":" + password
		authHeader = "Basic " + base64.StdEncoding.EncodeToString([]byte(cred))
	}

	return func(ctx context.Context, network, addr string) (net.Conn, error) {
		conn, err := baseDialer.DialContext(ctx, "tcp", proxyAddr)
		if err != nil {
			return nil, fmt.Errorf("连接 HTTP 代理 %s 失败: %w", proxyAddr, err)
		}

		// 若上下文带截止时间，将其应用到 CONNECT 握手阶段防止永久阻塞
		if deadline, ok := ctx.Deadline(); ok {
			_ = conn.SetDeadline(deadline)
		} else {
			_ = conn.SetDeadline(time.Now().Add(15 * time.Second))
		}

		connectReq := &http.Request{
			Method: http.MethodConnect,
			URL:    &url.URL{Opaque: addr},
			Host:   addr,
			Header: make(http.Header),
		}
		if authHeader != "" {
			connectReq.Header.Set("Proxy-Authorization", authHeader)
		}

		if err := connectReq.Write(conn); err != nil {
			_ = conn.Close()
			return nil, fmt.Errorf("发送代理 CONNECT 请求失败: %w", err)
		}

		br := bufio.NewReader(conn)
		resp, err := http.ReadResponse(br, connectReq)
		if err != nil {
			_ = conn.Close()
			return nil, fmt.Errorf("读取代理 CONNECT 响应失败: %w", err)
		}
		_ = resp.Body.Close()

		if resp.StatusCode != http.StatusOK {
			_ = conn.Close()
			return nil, fmt.Errorf("HTTP 代理拒绝 CONNECT 隧道: %s", resp.Status)
		}

		// 握手完成后清除临时截止时间，交由 gotd/td 自行管理连接生命周期
		_ = conn.SetDeadline(time.Time{})
		return conn, nil
	}
}
