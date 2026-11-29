package main

import (
	"context"
	"crypto/subtle"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"
)

const (
	bridgeTokenHeader    = "X-Bridge-Token"
	defaultBridgeHost    = "127.0.0.1"
	defaultBridgePort    = "8081"
	minBridgeTokenLength = 16
	maxRequestBytes      = 1 << 20 // 限制单次请求体最大 1MB，防止内存放大
)

// BridgeServer 封装基于 gotd/td 的 Telegram 个人账号 HTTP 桥接服务。
type BridgeServer struct {
	token    string
	sessions *SessionManager
	logins   *LoginManager
	qrLogins *QrLoginManager
}

func NewBridgeServer(token string) *BridgeServer {
	return &BridgeServer{
		token:    strings.TrimSpace(token),
		sessions: NewSessionManager(),
		logins:   NewLoginManager(),
		qrLogins: NewQrLoginManager(),
	}
}

func (s *BridgeServer) Close() {
	s.qrLogins.CloseAll()
	s.logins.CloseAll()
	s.sessions.CloseAll()
}

func (s *BridgeServer) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/health", s.handleHealth)

	// 交互式登录接口（手机号验证码与二维码扫码登录，用于获取 StringSession）
	mux.HandleFunc("/bridge/auth/start", s.withAuth(jsonEndpoint(s.logins.StartLogin)))
	mux.HandleFunc("/bridge/auth/verify", s.withAuth(jsonEndpoint(s.logins.VerifyLogin)))
	mux.HandleFunc("/bridge/auth/qr/start", s.withAuth(jsonEndpoint(s.qrLogins.StartQrLogin)))
	mux.HandleFunc("/bridge/auth/qr/poll", s.withAuth(jsonEndpoint(s.qrLogins.PollQrLogin)))

	// 个人账号 MTProto 业务能力接口
	mux.HandleFunc("/bridge/me", s.withAuth(jsonEndpoint(s.handleMe)))
	mux.HandleFunc("/bridge/dialogs", s.withAuth(jsonEndpoint(s.handleDialogs)))
	mux.HandleFunc("/bridge/messages/history", s.withAuth(jsonEndpoint(s.handleHistory)))
	mux.HandleFunc("/bridge/messages/search", s.withAuth(jsonEndpoint(s.handleSearch)))
	mux.HandleFunc("/bridge/messages/send", s.withAuth(jsonEndpoint(s.handleSendMessage)))
	mux.HandleFunc("/bridge/messages/edit", s.withAuth(jsonEndpoint(s.handleEditMessage)))
	mux.HandleFunc("/bridge/messages/delete", s.withAuth(jsonEndpoint(s.handleDeleteMessages)))
	mux.HandleFunc("/bridge/messages/forward", s.withAuth(jsonEndpoint(s.handleForwardMessages)))
	mux.HandleFunc("/bridge/messages/read", s.withAuth(jsonEndpoint(s.handleMarkRead)))
	mux.HandleFunc("/bridge/chat/resolve", s.withAuth(jsonEndpoint(s.handleResolveChat)))

	return mux
}

func (s *BridgeServer) handleHealth(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "仅支持 GET 方法"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "status": "UP"})
}

func (s *BridgeServer) withAuth(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			writeJSON(w, http.StatusMethodNotAllowed, map[string]any{"ok": false, "error": "仅支持 POST 方法"})
			return
		}
		// 强制默认拒绝（Fail-Closed）：任何情况下未配置有效令牌均不允许放行
		if len(s.token) < minBridgeTokenLength {
			writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "侧车未配置有效鉴权令牌，拒绝访问"})
			return
		}
		provided := strings.TrimSpace(r.Header.Get(bridgeTokenHeader))
		if subtle.ConstantTimeCompare([]byte(s.token), []byte(provided)) != 1 {
			writeJSON(w, http.StatusUnauthorized, map[string]any{"ok": false, "error": "无效或缺失 X-Bridge-Token 请求头"})
			return
		}
		next(w, r)
	}
}

// jsonEndpoint 统一处理 JSON 解码、上下文超时控制与标准响应封包。
func jsonEndpoint[Req any, Resp any](fn func(context.Context, Req) (Resp, error)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var req Req
		body := io.LimitReader(r.Body, maxRequestBytes)
		defer r.Body.Close()

		dec := json.NewDecoder(body)
		if err := dec.Decode(&req); err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]any{"ok": false, "error": "请求 JSON 解析失败: " + err.Error()})
			return
		}

		ctx, cancel := context.WithTimeout(r.Context(), 45*time.Second)
		defer cancel()

		result, err := fn(ctx, req)
		if err != nil {
			status := http.StatusBadGateway
			if errors.Is(err, context.DeadlineExceeded) {
				status = http.StatusGatewayTimeout
			}
			writeJSON(w, status, map[string]any{"ok": false, "error": err.Error()})
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "result": result})
	}
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

// resolveServerConfig 校验并解析侧车监听地址与强制鉴权令牌：
// 1) 默认且仅允许绑定本机回环地址 127.0.0.1，防止独立运行时误监听 0.0.0.0 暴露到局域网；
// 2) 强制要求配置不少于 16 位的 TG_BRIDGE_TOKEN，禁止无鉴权启动。
func resolveServerConfig(rawHost, rawPort, rawToken string) (string, string, error) {
	host := strings.TrimSpace(rawHost)
	if host == "" {
		host = defaultBridgeHost
	}
	if host != defaultBridgeHost {
		return "", "", fmt.Errorf("TG_BRIDGE_HOST 仅允许绑定本机回环地址 %s（拒绝暴露到局域网/全网卡）: %q", defaultBridgeHost, host)
	}

	port := strings.TrimSpace(rawPort)
	if port == "" {
		port = defaultBridgePort
	}
	portNum, err := strconv.Atoi(port)
	if err != nil || portNum < 1 || portNum > 65535 {
		return "", "", fmt.Errorf("TG_BRIDGE_PORT 端口号非法: %q", port)
	}

	token := strings.TrimSpace(rawToken)
	if token == "" {
		return "", "", errors.New("必须通过环境变量 TG_BRIDGE_TOKEN 配置高熵鉴权密钥（至少 16 位），禁止无鉴权启动")
	}
	if len(token) < minBridgeTokenLength {
		return "", "", fmt.Errorf("TG_BRIDGE_TOKEN 长度不足（当前 %d 位，至少需要 %d 位）", len(token), minBridgeTokenLength)
	}

	return net.JoinHostPort(host, strconv.Itoa(portNum)), token, nil
}

func main() {
	addr, token, err := resolveServerConfig(
		os.Getenv("TG_BRIDGE_HOST"),
		os.Getenv("TG_BRIDGE_PORT"),
		os.Getenv("TG_BRIDGE_TOKEN"),
	)
	if err != nil {
		log.Fatalf("侧车启动安全校验失败: %v", err)
	}
	if _, err := validateServerProxyURL(os.Getenv("TG_BRIDGE_PROXY_URL")); err != nil {
		log.Fatalf("侧车代理环境变量校验失败: %v", err)
	}

	bridge := NewBridgeServer(token)
	defer bridge.Close()

	srv := &http.Server{
		Addr:              addr,
		Handler:           bridge.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	stopCtx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	go func() {
		log.Printf("Muse Telegram 个人账号桥接服务 (gotd/td) 已启动，监听地址 %s（强制 X-Bridge-Token 鉴权）", addr)
		if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Fatalf("HTTP 服务异常退出: %v", err)
		}
	}()

	<-stopCtx.Done()
	log.Println("正在优雅关闭 Telegram 桥接服务...")
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = srv.Shutdown(shutdownCtx)
}
