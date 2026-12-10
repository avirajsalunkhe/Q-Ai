/** Light / dark / system theme. The choice is a UI preference only (localStorage), never sent to the server. */
export type ThemeChoice = "light" | "dark" | "system";

const KEY = "qai.theme";

export function storedTheme(
  storage: Pick<Storage, "getItem"> = localStorage,
): ThemeChoice {
  const v = storage.getItem(KEY);
  return v === "light" || v === "dark" ? v : "system";
}

export function resolveTheme(
  choice: ThemeChoice,
  prefersDark: boolean,
): "light" | "dark" {
  if (choice === "system") return prefersDark ? "dark" : "light";
  return choice;
}

export function applyTheme(choice: ThemeChoice): void {
  const prefersDark = window.matchMedia("(prefers-color-scheme: dark)").matches;
  document.documentElement.classList.toggle(
    "dark",
    resolveTheme(choice, prefersDark) === "dark",
  );
}

export function saveTheme(choice: ThemeChoice): void {
  if (choice === "system") localStorage.removeItem(KEY);
  else localStorage.setItem(KEY, choice);
  applyTheme(choice);
}
