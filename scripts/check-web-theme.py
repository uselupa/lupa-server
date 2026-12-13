"""Checks the web screen theme in lupa-server.

The web screen (app.css, app.js, index.html) lives in lupa-server. This script sits in
lupa-server at scripts/check-web-theme.py, next to the files it reads, and a copy is kept in
the lupa workspace repository for the cross-repository check. The screen must follow the system
light/dark setting (prefers-color-scheme), let the person override it with a switch that is
remembered, and keep every text colour at a contrast of at least 4.5 against the backgrounds
it is used on, in both themes. Run from anywhere: python3 scripts/check-web-theme.py
Set LUPA_WORKSPACE to the folder holding lupa-server if it is not next to this repository."""
import os
import re
import sys
from pathlib import Path

THEME_VARS = ("text", "muted", "brand", "val", "err", "kw", "str", "numc", "com", "ok", "http", "db")
SURFACES = ("bg", "panel", "raised")
FILLS = ("brand", "brandhov", "val")  # --ink is the text colour on these fills


def luminance(hex_colour):
    digits = hex_colour.lstrip("#")
    red, green, blue = (int(digits[i:i + 2], 16) / 255 for i in (0, 2, 4))

    def linear(channel):
        return channel / 12.92 if channel <= 0.03928 else ((channel + 0.055) / 1.055) ** 2.4

    return 0.2126 * linear(red) + 0.7152 * linear(green) + 0.0722 * linear(blue)


def contrast(first, second):
    lighter, darker = max(luminance(first), luminance(second)), min(luminance(first), luminance(second))
    return (lighter + 0.05) / (darker + 0.05)


def variables(block):
    return dict(re.findall(r"--([\w-]+):\s*(#[0-9A-Fa-f]{6})\b", block))


def block_after(css, selector):
    if selector not in css:
        return ""
    start = css.index(selector)
    opening = css.index("{", start)
    depth = 0
    for position in range(opening, len(css)):
        if css[position] == "{":
            depth += 1
        elif css[position] == "}":
            depth -= 1
            if depth == 0:
                return css[opening:position]
    raise AssertionError("unclosed block after " + selector)


def web_dir():
    here = Path(__file__).resolve().parents[1] / "src/main/resources/dev/lupa/server/web"
    if here.is_dir():
        return here
    workspace = Path(os.environ.get("LUPA_WORKSPACE", Path(__file__).resolve().parents[2]))
    for found in (workspace / "lupa-server" / "src/main/resources/dev/lupa/server/web",
                  workspace / "src/main/resources/dev/lupa/server/web"):
        if found.is_dir():
            return found
    raise AssertionError(
        "web screen not found at %s (run from the lupa-server repository, clone it next to "
        "this repository, or set LUPA_WORKSPACE)" % here)


def main():
    failures = []

    def check(condition, message):
        if not condition:
            failures.append(message)

    web = web_dir()
    css = (web / "app.css").read_text()
    html = (web / "index.html").read_text()
    js = (web / "app.js").read_text()

    light = variables(block_after(css, ":root {"))
    system_dark_block = block_after(css, '@media (prefers-color-scheme: dark)')
    dark_from_system = variables(block_after(system_dark_block, ':root:not([data-theme="light"])'))
    dark_from_override = variables(block_after(css, ':root[data-theme="dark"]'))
    check(bool(dark_from_system), "no dark variables under prefers-color-scheme")
    check(dark_from_system == dark_from_override,
          "the dark variables follow different values under the system setting and under the override")
    check(set(light) == set(dark_from_override),
          "light and dark define different variables: light-only %s, dark-only %s"
          % (sorted(set(light) - set(dark_from_override)), sorted(set(dark_from_override) - set(light))))

    for name, theme in (("light", light), ("dark", dark_from_override)):
        missing = [colour for colour in THEME_VARS + SURFACES + ("ink", "brandhov") if colour not in theme]
        if missing:
            failures.append("%s theme does not define: %s" % (name, ", ".join(missing)))
            continue
        for colour in THEME_VARS:
            for surface in SURFACES:
                ratio = contrast(theme[colour], theme[surface])
                if ratio < 4.5:
                    failures.append("%s: --%s on --%s is %.2f, below 4.5" % (name, colour, surface, ratio))
        for fill in FILLS:
            ratio = contrast(theme["ink"], theme[fill])
            if ratio < 4.5:
                failures.append("%s: --ink on --%s is %.2f, below 4.5" % (name, fill, ratio))
        lowest_text = min(contrast(theme[colour], theme[surface]) for colour in THEME_VARS for surface in SURFACES)
        lowest_fill = min(contrast(theme["ink"], theme[fill]) for fill in FILLS)
        print("%s theme: lowest text contrast %.2f, lowest text-on-fill contrast %.2f"
              % (name, lowest_text, lowest_fill))

    check("color-scheme: light" in css and "color-scheme: dark" in css,
          "color-scheme is not set for both themes, so form controls may not follow")
    without_variables = re.sub(r"--[\w-]+:\s*#[0-9A-Fa-f]{6}", "", css)
    for colour in ("#ff8266", "#7fd6a9", "#7cc4ff", "#b9a3ff", "#ff7a8a", "#8be0a8", "#4cae82"):
        check(colour not in without_variables.lower(),
              "hard-coded colour %s is still used outside the theme variables" % colour)

    check('id="theme"' in html, "index.html has no theme switch button")
    theme_js = (web / "theme.js").read_text() if (web / "theme.js").is_file() else ""
    check('<script src="theme.js"></script>' in html and 'href="app.css"' in html
          and html.index('<script src="theme.js"></script>') < html.index('href="app.css"'),
          "the saved theme is not applied by theme.js before the stylesheet loads")
    check(not re.search(r"<script(?![^>]*\bsrc=)[^>]*>", html),
          "index.html has an inline script, which the server's Content-Security-Policy blocks")
    check('name="color-scheme" content="light dark"' in html, "index.html does not declare light dark colour schemes")
    check('localStorage.getItem("lupa.theme")' in theme_js and 'localStorage.getItem("lupa.theme")' in js,
          "the theme choice is not read from local storage under the same key")
    check('matchMedia("(prefers-color-scheme: dark)")' in js, "app.js does not follow a system theme change")
    check("data-theme-choice" in js and '"system"' in js,
          "Settings has no System/Light/Dark choice to return from an override to the system setting")
    check('$("theme").addEventListener("click"' in js and "setThemeChoice(" in js, "the top bar switch is not wired")
    check(not re.search(r"rgba\(255,\s*255,\s*255", css),
          "a white tint is used in app.css: it is invisible on the light theme, use a theme variable")

    if failures:
        for failure in failures:
            print("FAILED:", failure)
        return 1
    print("OK: the web screen follows prefers-color-scheme, the switch overrides and remembers the choice, "
          "and every text colour keeps at least 4.5 contrast in both themes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
