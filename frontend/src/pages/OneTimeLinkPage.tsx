import { useState, type FormEvent } from "react";
import { Link } from "react-router-dom";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { ErrorText, Field, Input, Notice } from "@/components/ui/form";
import { errorMessage, publicPost } from "@/lib/session";

/** Reads the one-time token from the URL fragment (never sent to servers, proxies or logs). */
export function tokenFromHash(hash: string): string | null {
  const params = new URLSearchParams(
    hash.startsWith("#") ? hash.slice(1) : hash,
  );
  const token = params.get("token");
  return token && /^[A-Za-z0-9_-]{20,64}$/.test(token) ? token : null;
}

/** Activation (set first password) and password reset share the same flow: token + new password. */
export function OneTimeLinkPage({ mode }: { mode: "activate" | "reset" }) {
  const [token] = useState(() => tokenFromHash(window.location.hash));
  const [password, setPassword] = useState("");
  const [confirm, setConfirm] = useState("");
  const [error, setError] = useState<string | null>(null);
  const [done, setDone] = useState(false);
  const [busy, setBusy] = useState(false);
  const title =
    mode === "activate" ? "Activate your account" : "Choose a new password";

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (password !== confirm) {
      setError("Passwords do not match");
      return;
    }
    setBusy(true);
    setError(null);
    try {
      if (mode === "activate") {
        await publicPost("/api/v1/auth/activate", { token, password });
      } else {
        await publicPost("/api/v1/auth/password-reset/confirm", {
          token,
          newPassword: password,
        });
      }
      window.history.replaceState(null, "", window.location.pathname);
      setDone(true);
    } catch (e) {
      setError(errorMessage(e));
    } finally {
      setBusy(false);
    }
  }

  return (
    <main className="flex min-h-screen items-center justify-center p-6">
      <Card className="w-full max-w-sm">
        <CardHeader>
          <CardTitle className="text-lg">{title}</CardTitle>
        </CardHeader>
        <CardContent className="space-y-4">
          {!token && (
            <ErrorText>
              This link is incomplete or invalid. Ask an administrator for a new
              one.
            </ErrorText>
          )}
          {done ? (
            <>
              <Notice>Password saved. You can sign in now.</Notice>
              <Link className="text-primary underline" to="/login">
                Go to sign-in
              </Link>
            </>
          ) : (
            token && (
              <form className="space-y-4" onSubmit={(e) => void submit(e)}>
                <Field
                  label="New password"
                  hint="12–128 characters, not your e-mail address."
                >
                  <Input
                    type="password"
                    autoComplete="new-password"
                    minLength={12}
                    maxLength={128}
                    required
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                  />
                </Field>
                <Field label="Repeat password">
                  <Input
                    type="password"
                    autoComplete="new-password"
                    required
                    value={confirm}
                    onChange={(e) => setConfirm(e.target.value)}
                  />
                </Field>
                <ErrorText>{error}</ErrorText>
                <Button type="submit" className="w-full" disabled={busy}>
                  Save password
                </Button>
              </form>
            )
          )}
        </CardContent>
      </Card>
    </main>
  );
}
