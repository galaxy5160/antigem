package cline

import (
	"os"
	"path/filepath"
	"testing"
)

func TestByokEnvAndConfigSummary(t *testing.T) {
	home := t.TempDir()
	settingsDir := filepath.Join(home, ".cline", "settings")
	if err := os.MkdirAll(settingsDir, 0755); err != nil {
		t.Fatal(err)
	}
	content := `{
  "version": 1,
  "lastUsedProvider": "gemini",
  "providers": {
    "gemini": {
      "settings": {
        "provider": "gemini",
        "apiKey": "secret-test-key",
        "model": "gemini-2.5-flash"
      },
      "updatedAt": "2026-12-03T00:00:00Z",
      "tokenSource": "manual"
    }
  }
}`
	if err := os.WriteFile(filepath.Join(settingsDir, "providers.json"), []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	m := NewManager(home, home, "")
	summary := m.ConfigSummary()
	if !summary.Configured || summary.LastUsedProvider != "gemini" || !summary.HasAPIKey || summary.Model != "gemini-2.5-flash" {
		t.Fatalf("unexpected ConfigSummary: %+v", summary)
	}
	env := m.byokEnv()
	if len(env) != 3 {
		t.Fatalf("expected 3 env vars, got %v", env)
	}
}

func TestOAuthSkipsByokEnv(t *testing.T) {
	home := t.TempDir()
	settingsDir := filepath.Join(home, ".cline", "settings")
	_ = os.MkdirAll(settingsDir, 0755)
	content := `{
  "version": 1,
  "lastUsedProvider": "cline",
  "providers": {
    "cline": {
      "settings": { "provider": "cline", "apiKey": "oauth-token" },
      "tokenSource": "oauth"
    }
  }
}`
	_ = os.WriteFile(filepath.Join(settingsDir, "providers.json"), []byte(content), 0600)
	m := NewManager(home, home, "")
	if env := m.byokEnv(); len(env) != 0 {
		t.Fatalf("expected no BYOK env override for oauth provider, got %v", env)
	}
}

func TestOAuthLogParsingAndSecretsSummary(t *testing.T) {
	home := t.TempDir()
	m := NewManager(home, home, "")
	m.oauthMu.Lock()
	m.oauth = &OAuthState{Method: "cline", Running: true}
	m.oauthMu.Unlock()

	m.observeAuthLine("[acp/auth] Enter this code in your browser: CZSC-VRCR")
	m.observeAuthLine("[acp/auth] https://authkit.cline.bot/device?user_code=CZSC-VRCR")
	st := m.OAuthStatus()
	if st == nil || st.UserCode != "CZSC-VRCR" || st.URL != "https://authkit.cline.bot/device?user_code=CZSC-VRCR" {
		t.Fatalf("unexpected OAuthStatus: %+v", st)
	}

	dataDir := filepath.Join(home, ".cline", "data")
	if err := os.MkdirAll(dataDir, 0755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dataDir, "secrets.json"), []byte(`{"cline:clineAccountId":"acct-123"}`), 0600); err != nil {
		t.Fatal(err)
	}
	summary := m.ConfigSummary()
	if !summary.Configured || !summary.IsOAuth || summary.LastUsedProvider != "cline" {
		t.Fatalf("expected OAuth configured from secrets.json, got %+v", summary)
	}

	m.LogoutOAuth()
	after := m.ConfigSummary()
	if after.Configured {
		t.Fatalf("expected LogoutOAuth to clear configured state, got %+v", after)
	}
}
