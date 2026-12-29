#!/usr/bin/env python3
"""Patch BaaRai/ARTEX server/auth.go to allow passwordless local mobile mode when ARTEX_MOBILE_NO_AUTH=1."""

import os
import sys

def main() -> None:
    path = sys.argv[1]
    with open(path, "r", encoding="utf-8") as f:
        src = f.read()

    if "ARTEX_MOBILE_NO_AUTH" in src:
        print("auth.go already patched for ARTEX_MOBILE_NO_AUTH")
        return

    # 1. Patch requireAuth to auto-authenticate local admin when ARTEX_MOBILE_NO_AUTH=1
    old_require_auth = """\t\tpr, err := s.authenticate(r)
\t\tif err != nil {
\t\t\twriteAuthError(w, err)
\t\t\treturn
\t\t}"""
    new_require_auth = """		pr, err := s.authenticate(r)
		if err != nil {
			if os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" && isMobileLoopbackRequest(r) {
				pr = s.mobilePrincipal()
			} else {
				writeAuthError(w, err)
				return
			}
		}"""
    assert old_require_auth in src, "Could not find requireAuth block in server/auth.go"
    src = src.replace(old_require_auth, new_require_auth, 1)

    if '"crypto/subtle"' not in src:
        assert "import (" in src, "Could not find Go import block"
        src = src.replace("import (", 'import (\n\t"crypto/subtle"', 1)
    # Restrict passwordless mobile access to loopback clients only. LAN clients
    # must still authenticate even when the phone's console is shared over Wi-Fi.
    helper = """var artexMobileSessionToken = os.Getenv("ARTEX_MOBILE_SESSION_TOKEN")

func init() {
	_ = os.Unsetenv("ARTEX_MOBILE_SESSION_TOKEN")
}

func isMobileLoopbackRequest(r *http.Request) bool {
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err != nil {
		host = r.RemoteAddr
	}
	ip := net.ParseIP(strings.Trim(host, "[]"))
	if ip == nil || !ip.IsLoopback() {
		return false
	}
	expected := artexMobileSessionToken
	if expected == "" {
		return false
	}
	cookie, err := r.Cookie("artex_mobile_session")
	return err == nil && subtle.ConstantTimeCompare([]byte(cookie.Value), []byte(expected)) == 1
}

func (s *Server) mobilePrincipal() Principal {
	uid := int64(1)
	if s.m != nil && s.m.pg != nil {
		if u, err := s.m.pg.GetUserByUsername(artexUsername); err == nil && u != nil {
			uid = u.ID
		}
	}
	now := time.Now().UTC()
	return Principal{
		UserID: uid, Username: artexUsername, Method: AuthPassword,
		IssuedAt: now, ExpiresAt: now.Add(jwtTTL),
	}
}
"""
    insert_before = "func (s *Server) requireAuth("
    assert insert_before in src, "Could not find requireAuth declaration"
    if "func isMobileLoopbackRequest(" not in src:
        src = src.replace(insert_before, helper + insert_before, 1)

    # 2. Patch authStatus to report initialized: true when ARTEX_MOBILE_NO_AUTH=1
    old_auth_status = """func (s *Server) authStatus(w http.ResponseWriter, r *http.Request) {"""
    new_auth_status = """func (s *Server) authStatus(w http.ResponseWriter, r *http.Request) {
\tif os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" && isMobileLoopbackRequest(r) {
\t\twriteJSON(w, 200, map[string]any{"initialized": true})
\t\treturn
\t}"""
    assert old_auth_status in src, "Could not find authStatus in server/auth.go"
    src = src.replace(old_auth_status, new_auth_status, 1)

    # Preserve setup-token generation for LAN clients that still need normal authentication.

    with open(path, "w", encoding="utf-8") as f:
        f.write(src)

    # The permission middleware has a second authentication path for wildcard
    # routes under /api/auth/. Apply the same app-private loopback session there.
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(path)))
    routes_path = os.path.join(repo_root, "server", "routes.go")
    with open(routes_path, "r", encoding="utf-8") as f:
        routes_src = f.read()
    if '"os"' not in routes_src:
        assert "import (" in routes_src, "Could not find imports in server/routes.go"
        routes_src = routes_src.replace("import (", 'import (\n\t"os"', 1)
    old_route_auth = """\t\t\t\tif _, ok := requestPrincipal(r); !ok {
\t\t\t\t\tpr, err := s.authenticate(r)
\t\t\t\t\tif err != nil {
\t\t\t\t\t\twriteAuthError(w, err)
\t\t\t\t\t\treturn
\t\t\t\t\t}
\t\t\t\t\tr = withPrincipal(r, pr)
\t\t\t\t}"""
    new_route_auth = """\t\t\t\tif _, ok := requestPrincipal(r); !ok {
\t\t\t\t\tpr, err := s.authenticate(r)
\t\t\t\t\tif err != nil {
\t\t\t\t\t\tif os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" && isMobileLoopbackRequest(r) {
\t\t\t\t\t\t\tpr = s.mobilePrincipal()
\t\t\t\t\t\t} else {
\t\t\t\t\t\t\twriteAuthError(w, err)
\t\t\t\t\t\t\treturn
\t\t\t\t\t\t}
\t\t\t\t\t}
\t\t\t\t\tr = withPrincipal(r, pr)
\t\t\t\t}"""
    assert old_route_auth in routes_src, "Could not find permission middleware authentication block"
    routes_src = routes_src.replace(old_route_auth, new_route_auth, 1)
    with open(routes_path, "w", encoding="utf-8") as f:
        f.write(routes_src)

    # Exercise the local-session boundary in the same server package that is built.
    test_path = os.path.join(repo_root, "server", "artex_mobile_auth_test.go")
    mobile_test = """package server

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/Autumn-27/artex/server/perm"
)

func mobileTestRequest(path, remote, token string) *http.Request {
	r := httptest.NewRequest(http.MethodGet, path, nil)
	r.RemoteAddr = remote
	if token != "" {
		r.AddCookie(&http.Cookie{Name: "artex_mobile_session", Value: token})
	}
	return r
}

func TestArtexMobileLoopbackSessionRequiresPrivateCookie(t *testing.T) {
	old := artexMobileSessionToken
	artexMobileSessionToken = "test-private-token"
	defer func() { artexMobileSessionToken = old }()

	cases := []struct {
		name   string
		remote string
		token  string
		want   bool
	}{
		{"loopback with app cookie", "127.0.0.1:1234", "test-private-token", true},
		{"loopback without cookie", "127.0.0.1:1234", "", false},
		{"loopback with wrong cookie", "127.0.0.1:1234", "wrong", false},
		{"LAN with copied cookie", "192.168.1.20:1234", "test-private-token", false},
		{"IPv6 loopback with app cookie", "[::1]:1234", "test-private-token", true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			r := mobileTestRequest("http://127.0.0.1/api/test", tc.remote, tc.token)
			if got := isMobileLoopbackRequest(r); got != tc.want {
				t.Fatalf("isMobileLoopbackRequest() = %v, want %v", got, tc.want)
			}
		})
	}
}

func TestArtexMobileRequireAuthAllowsOnlyPrivateLoopbackSession(t *testing.T) {
	t.Setenv("ARTEX_MOBILE_NO_AUTH", "1")
	old := artexMobileSessionToken
	artexMobileSessionToken = "test-private-token"
	defer func() { artexMobileSessionToken = old }()

	called := false
	s := &Server{}
	h := s.requireAuth(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		called = true
		pr, ok := requestPrincipal(r)
		if !ok || pr.Username != artexUsername || pr.UserID != 1 {
			t.Errorf("unexpected mobile principal: %+v, present=%v", pr, ok)
		}
		if pr.IssuedAt.IsZero() || !pr.ExpiresAt.After(pr.IssuedAt) {
			t.Errorf("mobile principal has invalid session timestamps: %+v", pr)
		}
		w.WriteHeader(http.StatusNoContent)
	}))

	local := httptest.NewRecorder()
	h.ServeHTTP(local, mobileTestRequest("http://127.0.0.1/api/private", "127.0.0.1:1234", "test-private-token"))
	if local.Code != http.StatusNoContent || !called {
		t.Fatalf("local request status=%d handlerCalled=%v", local.Code, called)
	}

	called = false
	remote := httptest.NewRecorder()
	h.ServeHTTP(remote, mobileTestRequest("http://127.0.0.1/api/private", "192.168.1.20:1234", "test-private-token"))
	if remote.Code != http.StatusUnauthorized || called {
		t.Fatalf("LAN request status=%d handlerCalled=%v, want 401 and no handler", remote.Code, called)
	}
}

func TestArtexMobilePermissionFallbackUsesSameSessionGate(t *testing.T) {
	t.Setenv("ARTEX_MOBILE_NO_AUTH", "1")
	old := artexMobileSessionToken
	artexMobileSessionToken = "test-private-token"
	defer func() { artexMobileSessionToken = old }()

	mux := newAPIMux()
	s := &Server{}
	called := false
	s.handle(mux, "GET /api/{kind}/items", perm.Authenticated, func(w http.ResponseWriter, r *http.Request) {
		called = true
		if _, ok := requestPrincipal(r); !ok {
			t.Error("permission fallback did not attach a principal")
		}
		w.WriteHeader(http.StatusNoContent)
	})
	h := s.requireAuth(s.requirePerm(mux))
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, mobileTestRequest("http://127.0.0.1/api/auth/items", "127.0.0.1:1234", "test-private-token"))
	if rec.Code != http.StatusNoContent || !called {
		t.Fatalf("permission fallback status=%d handlerCalled=%v", rec.Code, called)
	}
}
"""
    with open(test_path, "w", encoding="utf-8") as f:
        f.write(mobile_test)

    # Give the Android WebView a client-side session marker. The backend accepts
    # it only with the app-private loopback session cookie; LAN auth stays enabled.
    auth_path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(path))), "web", "src", "lib", "auth.ts")
    with open(auth_path, "r", encoding="utf-8") as f:
        auth_src = f.read()
    old_token = 'return localStorage.getItem(TOKEN_KEY) ?? (process.env.NEXT_PUBLIC_MOCK === "1" ? "mock-demo" : null);'
    new_token = '''const stored = localStorage.getItem(TOKEN_KEY);
    if (stored) return stored;
    if (process.env.NEXT_PUBLIC_ARTEX_MOBILE === "1") {
      // Persist the mobile marker immediately: api-fetch reads localStorage directly,
      // while the layout guard calls auth.getToken(). Both must see the same session.
      localStorage.setItem(TOKEN_KEY, "artex-mobile-local");
      // Next.js proxy checks the artex_token cookie before rendering protected routes.
      // Set the same non-secret marker that auth.setToken() writes, or /chat and /login
      // redirect to each other and the WebView flashes a blank page repeatedly.
      const secure = window.location.protocol === "https:" ? "; Secure" : "";
      document.cookie = `${TOKEN_KEY}=1; path=/; max-age=604800; SameSite=Lax${secure}`;
      return "artex-mobile-local";
    }
    return process.env.NEXT_PUBLIC_MOCK === "1" ? "mock-demo" : null;'''
    assert old_token in auth_src, "Could not find auth token fallback"
    auth_src = auth_src.replace(old_token, new_token, 1)
    with open(auth_path, "w", encoding="utf-8") as f:
        f.write(auth_src)

    print("Patched ARTEX Mobile local auto-entry (loopback-only auth bypass)")


if __name__ == "__main__":
    main()
