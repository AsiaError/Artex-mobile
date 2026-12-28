#!/usr/bin/env python3
"""Patch BaaRai/ARTEX server/auth.go to allow passwordless local mobile mode when ARTEX_MOBILE_NO_AUTH=1."""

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
\t\t\tif os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" {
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

    # 2. Patch authStatus to report initialized: true when ARTEX_MOBILE_NO_AUTH=1
    old_auth_status = """func (s *Server) authStatus(w http.ResponseWriter, r *http.Request) {"""
    new_auth_status = """func (s *Server) authStatus(w http.ResponseWriter, r *http.Request) {
\tif os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" {
\t\twriteJSON(w, 200, map[string]any{"initialized": true})
\t\treturn
\t}"""
    assert old_auth_status in src, "Could not find authStatus in server/auth.go"
    src = src.replace(old_auth_status, new_auth_status, 1)

    # 3. Patch initSetupToken to skip generating setup token when ARTEX_MOBILE_NO_AUTH=1
    old_setup_token = """func (s *Server) initSetupToken() {"""
    new_setup_token = """func (s *Server) initSetupToken() {
\tif os.Getenv("ARTEX_MOBILE_NO_AUTH") == "1" {
\t\treturn
\t}"""
    assert old_setup_token in src, "Could not find initSetupToken in server/auth.go"
    src = src.replace(old_setup_token, new_setup_token, 1)

    with open(path, "w", encoding="utf-8") as f:
        f.write(src)
    print("Patched server/auth.go for ARTEX_MOBILE_NO_AUTH=1")


if __name__ == "__main__":
    main()
