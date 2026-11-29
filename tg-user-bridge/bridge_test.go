package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gotd/td/session"
	"github.com/gotd/td/tg"
)

func TestStringSessionStorageRoundTrip(t *testing.T) {
	ctx := context.Background()

	// 空字符串初始化应返回 ErrNotFound
	empty, err := NewStringSessionStorage("")
	if err != nil {
		t.Fatalf("空字符串初始化失败: %v", err)
	}
	if _, err := empty.LoadSession(ctx); err != session.ErrNotFound {
		t.Fatalf("预期返回 session.ErrNotFound，实际: %v", err)
	}

	// 写入数据后导出单行字符串并重新恢复
	sample := []byte(`{"Version":1,"Data":{"DC":5,"Addr":"149.154.171.5:443"}}`)
	if err := empty.StoreSession(ctx, sample); err != nil {
		t.Fatalf("写入会话失败: %v", err)
	}
	encoded := empty.String()
	if !strings.HasPrefix(encoded, sessionStringPrefix) {
		t.Fatalf("编码前缀不匹配: %s", encoded)
	}

	restored, err := NewStringSessionStorage(encoded)
	if err != nil {
		t.Fatalf("反序列化会话字符串失败: %v", err)
	}
	loaded, err := restored.LoadSession(ctx)
	if err != nil {
		t.Fatalf("读取恢复后的会话失败: %v", err)
	}
	if !bytes.Equal(loaded, sample) {
		t.Fatalf("恢复数据不一致: got=%q want=%q", string(loaded), string(sample))
	}

	// 非法格式应报错
	if _, err := NewStringSessionStorage("tg_sess_v1:!!!not-base64!!!"); err == nil {
		t.Fatalf("非法 Base64 字符串应当返回错误")
	}

	// 兼容 Python Telethon v1 StringSession（'1' + Base64URL(dc(1B) + ipv4(4B) + port(2B) + authKey(256B))）
	rawTelethon := make([]byte, 1+4+2+256)
	rawTelethon[0] = 2
	copy(rawTelethon[1:5], []byte{149, 154, 167, 50})
	binary.BigEndian.PutUint16(rawTelethon[5:7], 443)
	for i := 7; i < len(rawTelethon); i++ {
		rawTelethon[i] = byte(i)
	}
	telethonStr := "1" + base64.URLEncoding.EncodeToString(rawTelethon)
	fromTelethon, err := NewStringSessionStorage(telethonStr)
	if err != nil {
		t.Fatalf("Telethon StringSession 解析失败: %v", err)
	}
	if !strings.HasPrefix(fromTelethon.String(), sessionStringPrefix) {
		t.Fatalf("Telethon 会话转换后应输出 %s 前缀，实际: %s", sessionStringPrefix, fromTelethon.String())
	}
	if loadedTelethon, err := fromTelethon.LoadSession(ctx); err != nil || !strings.Contains(string(loadedTelethon), "149.154.167.50:443") {
		t.Fatalf("Telethon 会话加载内容异常: err=%v data=%s", err, string(loadedTelethon))
	}
}

func TestPeerCacheAndHelperParsing(t *testing.T) {
	cache := newPeerCache()
	cache.RememberUsers([]tg.UserClass{
		&tg.User{ID: 1001, AccessHash: 99999, Username: "MuseUser"},
	})
	cache.RememberChats([]tg.ChatClass{
		&tg.Channel{ID: 2002, AccessHash: 88888, Username: "MuseGroup", Megagroup: true},
	})

	if h, ok := cache.LookupUserHash(1001); !ok || h != 99999 {
		t.Fatalf("用户 access_hash 缓存命中异常: ok=%v hash=%d", ok, h)
	}
	if h, ok := cache.LookupChannelHash(2002); !ok || h != 88888 {
		t.Fatalf("频道 access_hash 缓存命中异常: ok=%v hash=%d", ok, h)
	}
	if peer, ok := cache.LookupUsername("@museuser"); !ok || peer == nil {
		t.Fatalf("用户名大小写不敏感缓存未命中")
	}

	if !isSignedDigits("-100123456") || !isSignedDigits("42") || isSignedDigits("@muse") || isSignedDigits("-") {
		t.Fatalf("isSignedDigits 校验逻辑异常")
	}

	if dt, desc := describeSentCodeType(&tg.AuthSentCodeTypeApp{Length: 5}); dt != "app" || !strings.Contains(desc, "5") {
		t.Fatalf("App 渠道解析异常: type=%s desc=%s", dt, desc)
	}
	if dt, _ := describeSentCodeType(&tg.AuthSentCodeTypeSMS{Length: 5}); dt != "sms" {
		t.Fatalf("SMS 渠道解析异常: type=%s", dt)
	}
	if dt, desc := describeSentCodeType(&tg.AuthSentCodeTypeEmailCode{EmailPattern: "s***@example.com", Length: 6}); dt != "email" || !strings.Contains(desc, "s***@example.com") {
		t.Fatalf("Email 渠道解析异常: type=%s desc=%s", dt, desc)
	}
}

func TestBridgeHTTPAuthAndHealth(t *testing.T) {
	bridge := NewBridgeServer("bridge-secret-123")
	defer bridge.Close()
	handler := bridge.Handler()

	// 健康检查无需鉴权
	req := httptest.NewRequest(http.MethodGet, "/health", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("预期 /health 返回 200，实际 %d", rec.Code)
	}

	// 缺少 X-Bridge-Token 应被拒绝（401）
	req2 := httptest.NewRequest(http.MethodPost, "/bridge/me", strings.NewReader(`{}`))
	rec2 := httptest.NewRecorder()
	handler.ServeHTTP(rec2, req2)
	if rec2.Code != http.StatusUnauthorized {
		t.Fatalf("缺少鉴权头预期 401，实际 %d", rec2.Code)
	}

	// 携带正确令牌但参数缺失时应返回结构化 JSON 错误
	req3 := httptest.NewRequest(http.MethodPost, "/bridge/me", strings.NewReader(`{"apiId":0}`))
	req3.Header.Set(bridgeTokenHeader, "bridge-secret-123")
	rec3 := httptest.NewRecorder()
	handler.ServeHTTP(rec3, req3)
	if rec3.Code != http.StatusBadGateway {
		t.Fatalf("预期参数校验失败返回 502，实际 %d", rec3.Code)
	}
	var resp map[string]any
	if err := json.Unmarshal(rec3.Body.Bytes(), &resp); err != nil {
		t.Fatalf("响应非合法 JSON: %v", err)
	}
	if okVal, _ := resp["ok"].(bool); okVal {
		t.Fatalf("预期 ok=false，实际 true")
	}

	// 未配置有效令牌的实例必须默认拒绝（Fail-Closed），禁止无鉴权放行
	unauthBridge := NewBridgeServer("")
	defer unauthBridge.Close()
	req4 := httptest.NewRequest(http.MethodPost, "/bridge/me", strings.NewReader(`{}`))
	rec4 := httptest.NewRecorder()
	unauthBridge.Handler().ServeHTTP(rec4, req4)
	if rec4.Code != http.StatusUnauthorized {
		t.Fatalf("空令牌服务端预期 401 拒绝，实际 %d", rec4.Code)
	}
}

func TestResolveServerConfigEnforcesLoopbackAndMandatoryToken(t *testing.T) {
	// 默认 host 为 127.0.0.1、默认端口 8081，强令牌通过
	addr, token, err := resolveServerConfig("", "", "0123456789abcdef")
	if err != nil {
		t.Fatalf("预期合法配置通过，实际报错: %v", err)
	}
	if addr != "127.0.0.1:8081" {
		t.Fatalf("默认监听地址必须为 127.0.0.1:8081，实际: %s", addr)
	}
	if token != "0123456789abcdef" {
		t.Fatalf("令牌解析不一致: %q", token)
	}

	// token 为空或长度不足 16 位必须拒绝启动
	if _, _, err := resolveServerConfig("127.0.0.1", "8081", ""); err == nil {
		t.Fatalf("空 TG_BRIDGE_TOKEN 应当拒绝启动")
	}
	if _, _, err := resolveServerConfig("127.0.0.1", "8081", "short-token"); err == nil {
		t.Fatalf("过短 TG_BRIDGE_TOKEN 应当拒绝启动")
	}

	// 禁止监听 0.0.0.0、:: 或任意非 127.0.0.1 地址暴露到局域网
	for _, badHost := range []string{"0.0.0.0", "::", "192.168.1.10", "localhost"} {
		if _, _, err := resolveServerConfig(badHost, "8081", "0123456789abcdef"); err == nil {
			t.Fatalf("预期拒绝非 127.0.0.1 监听地址 %q", badHost)
		}
	}

	// 非法端口必须拒绝
	if _, _, err := resolveServerConfig("127.0.0.1", "abc", "0123456789abcdef"); err == nil {
		t.Fatalf("非法端口号应当拒绝启动")
	}
}

func TestProxyPolicyRejectsRequestOverrideAndMetadataUrls(t *testing.T) {
	// 禁止请求体传入 proxyHost 或 proxyPort
	if _, err := buildResolver("127.0.0.1", 7890); err == nil {
		t.Fatalf("请求体指定 proxyHost 应当被拒绝")
	}
	if _, err := buildResolver("", 7890); err == nil {
		t.Fatalf("请求体指定 proxyPort 应当被拒绝")
	}

	// 合法服务端静态代理放行
	if u, err := validateServerProxyURL(""); err != nil || u != nil {
		t.Fatalf("空静态代理应直连放行: u=%v err=%v", u, err)
	}
	if u, err := validateServerProxyURL("socks5://127.0.0.1:1080"); err != nil || u == nil {
		t.Fatalf("合法 socks5 静态代理应放行: u=%v err=%v", u, err)
	}

	// 非法协议、缺端口、含路径或指向云元数据/链路本地地址必须拒绝
	for _, bad := range []string{
		"http://169.254.169.254:80",
		"http://user@169.254.169.254:80",
		"http://metadata.google.internal:80",
		"http://[fe80::1]:8080",
		"ftp://127.0.0.1:21",
		"http://127.0.0.1",
		"http://127.0.0.1:7890/extra",
	} {
		if _, err := validateServerProxyURL(bad); err == nil {
			t.Fatalf("预期拒绝非法静态代理地址 %q", bad)
		}
	}
}
