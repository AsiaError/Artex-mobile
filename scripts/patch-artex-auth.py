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
    new_require_auth = """\t\tpr, err := s.authenticate(r)
\t\tif err != nil {
\t\t\tif os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" && isMobileLoopbackRequest(r) {
\t\t\t\tuid := int64(1)
\t\t\t\tif s.m != nil && s.m.pg != nil {
\t\t\t\t\tif u, uerr := s.m.pg.GetUserByUsername(artexUsername); uerr == nil && u != nil {
\t\t\t\t\t\tuid = u.ID
\t\t\t\t\t}
\t\t\t\t}
\t\t\t\tpr = Principal{
\t\t\t\t\tUserID:   uid,
\t\t\t\t\tUsername: artexUsername,
\t\t\t\t\tMethod:   AuthPassword,
\t\t\t\t}
\t\t\t} else {
\t\t\t\twriteAuthError(w, err)
\t\t\t\treturn
\t\t\t}
\t\t}"""
    assert old_require_auth in src, "Could not find requireAuth block in server/auth.go"
    src = src.replace(old_require_auth, new_require_auth, 1)

    if '"crypto/subtle"' not in src:
        assert "import (" in src, "Could not find Go import block"
        src = src.replace("import (", 'import (\n\t"crypto/subtle"', 1)
    # Restrict passwordless mobile access to loopback clients only. LAN clients
    # must still authenticate even when the phone's console is shared over Wi-Fi.
    helper = """func isMobileLoopbackRequest(r *http.Request) bool {
\thost, _, err := net.SplitHostPort(r.RemoteAddr)
\tif err != nil {
\t\thost = r.RemoteAddr
\t}
\tip := net.ParseIP(strings.Trim(host, "[]"))
\tif ip == nil || !ip.IsLoopback() {
\t\treturn false
\t}
\texpected := artexMobileSessionToken
\tif expected == "" {
\t\treturn false
\t}
\tcookie, err := r.Cookie("artex_mobile_session")
\treturn err == nil && subtle.ConstantTimeCompare([]byte(cookie.Value), []byte(expected)) == 1
}

"""
    # Capture the token in memory, then remove it from the process environment so
    # agent shell children do not inherit the local WebView credential.
    token_init = """var artexMobileSessionToken = os.Getenv("ARTEX_MOBILE_SESSION_TOKEN")

func init() {
\t_ = os.Unsetenv("ARTEX_MOBILE_SESSION_TOKEN")
}

"""
    if "var artexMobileSessionToken =" not in src:
        token_insert = "func isMobileLoopbackRequest("
        assert token_insert in src, "Could not find mobile session helper"
        src = src.replace(token_insert, token_init + token_insert, 1)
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
\t\t\t\t\t\t\tuid := int64(1)
\t\t\t\t\t\t\tif s.m != nil && s.m.pg != nil {
\t\t\t\t\t\t\t\tif u, uerr := s.m.pg.GetUserByUsername(artexUsername); uerr == nil && u != nil {
\t\t\t\t\t\t\t\t\tuid = u.ID
\t\t\t\t\t\t\t\t}
\t\t\t\t\t\t\t}
\t\t\t\t\t\t\tpr = Principal{UserID: uid, Username: artexUsername, Method: AuthPassword}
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

    # Give the Android WebView a client-side session marker. The backend accepts
    # it only with the app-private loopback session cookie; LAN auth stays enabled.
    auth_path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(path))), "web", "src", "lib", "auth.ts")
    with open(auth_path, "r", encoding="utf-8") as f:
        auth_src = f.read()
    old_token = 'return localStorage.getItem(TOKEN_KEY) ?? (process.env.NEXT_PUBLIC_MOCK === "1" ? "mock-demo" : null);'
    new_token = 'return localStorage.getItem(TOKEN_KEY) ?? (process.env.NEXT_PUBLIC_ARTEX_MOBILE === "1" ? "artex-mobile-local" : process.env.NEXT_PUBLIC_MOCK === "1" ? "mock-demo" : null);'
    assert old_token in auth_src, "Could not find auth token fallback"
    auth_src = auth_src.replace(old_token, new_token, 1)
    with open(auth_path, "w", encoding="utf-8") as f:
        f.write(auth_src)

    print("Patched ARTEX Mobile local auto-entry (loopback-only auth bypass)")


if __name__ == "__main__":
    main()
