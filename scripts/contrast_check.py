#!/usr/bin/env python3
"""LIB-58 / NFR-07: WCAG 2.1 contrast ratios for the colour pairs in static/css/app.css.

Relative luminance and contrast ratio as defined in WCAG 2.1 (SC 1.4.3, 1.4.11):
  channel c = s/12.92 if s <= 0.04045 else ((s + 0.055) / 1.055) ** 2.4   (s = 8-bit value / 255)
  L = 0.2126 R + 0.7152 G + 0.0722 B
  ratio = (L_lighter + 0.05) / (L_darker + 0.05)

"Old" = colours at 36f487d (as reviewed in PR-LIB-58), "New" = colours after the review fix.
Prints a Markdown table; exits non-zero if any new pair is below its threshold.
Usage: python3 scripts/contrast_check.py
"""
import sys


def luminance(hex_colour):
    h = hex_colour.lstrip("#")
    channels = [int(h[i:i + 2], 16) / 255 for i in (0, 2, 4)]
    r, g, b = [c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4 for c in channels]
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def ratio(a, b):
    hi, lo = sorted((luminance(a), luminance(b)), reverse=True)
    return (hi + 0.05) / (lo + 0.05)


# (use, old fg, old bg, new fg, new bg, required ratio)
PAIRS = [
    ("Pill AVAILABLE / FULFILLED / ONTIME", "#2f8a57", "#e6f4ec", "#1e7a46", "#e6f4ec", 4.5),
    ("Pill LOANED / OVERDUE", "#dc3545", "#fdecee", "#b02a37", "#fdecee", 4.5),
    ("Pill RESERVED / READY", "#9a6b00", "#fff6db", "#7a5500", "#fff6db", 4.5),
    ("Pill WAITING", "#0d6efd", "#e7f0ff", "#0a58ca", "#e7f0ff", 4.5),
    ("Pill WITHDRAWN / CANCELLED / EXPIRED", "#6c757d", "#f1f3f5", "#5c636a", "#f1f3f5", 4.5),
    ("White on .btn-success (Sign In, Check, Confirm loan, hold-shelf link)", "#ffffff", "#2f8a57", "#ffffff", "#1e7a46", 4.5),
    ("White on .btn-success:hover", "#ffffff", "#26744a", "#ffffff", "#186139", 4.5),
    ("White on .btn-primary, blue table header, .tag-primary", "#ffffff", "#0d6efd", "#ffffff", "#0b5ed7", 4.5),
    ("White on .btn-primary:hover, .btn-outline:hover", "#ffffff", "#0b5ed7", "#ffffff", "#0a58ca", 4.5),
    ("White on .btn-secondary", "#ffffff", "#6c757d", "#ffffff", "#5c636a", 4.5),
    ("White on .btn-outline-danger:hover", "#ffffff", "#dc3545", "#ffffff", "#b02a37", 4.5),
    (".btn-outline-danger text on white", "#dc3545", "#ffffff", "#b02a37", "#ffffff", 4.5),
    ("Link / .btn-outline text on white", "#0d6efd", "#ffffff", "#0b5ed7", "#ffffff", 4.5),
    ("Link on page background --bg", "#0d6efd", "#f4f6f9", "#0b5ed7", "#f4f6f9", 4.5),
    (".stock.ok text on white", "#2f8a57", "#ffffff", "#1e7a46", "#ffffff", 4.5),
    (".stock.out text on white", "#9a6b00", "#ffffff", "#7a5500", "#ffffff", 4.5),
    (".muted on white (cards, footer, captions)", "#6c757d", "#ffffff", "#5c636a", "#ffffff", 4.5),
    (".muted on --bg (back link, page head)", "#6c757d", "#f4f6f9", "#5c636a", "#f4f6f9", 4.5),
    (".muted on #f8f9fa (card foot, confirm facts)", "#6c757d", "#f8f9fa", "#5c636a", "#f8f9fa", 4.5),
    (".muted on filter panel #f0f2f5 (hint)", "#6c757d", "#f0f2f5", "#5c636a", "#f0f2f5", 4.5),
    ("Input placeholder on white", "#9aa1a9", "#ffffff", "#6c757d", "#ffffff", 4.5),
    ("Body text --fg on --bg (unchanged)", "#212529", "#f4f6f9", "#212529", "#f4f6f9", 4.5),
    ("Nav link --nav-fg on --nav (unchanged)", "#c9ced4", "#212529", "#c9ced4", "#212529", 4.5),
    ("Nav Circulation Desk --mgmt on --nav (unchanged)", "#ffc107", "#212529", "#ffc107", "#212529", 4.5),
    ("Alert error text (unchanged)", "#a52834", "#fdecee", "#a52834", "#fdecee", 4.5),
    ("Alert success text (unchanged)", "#1f6b42", "#e6f4ec", "#1f6b42", "#e6f4ec", 4.5),
    ("Page title, 2rem bold = large text, on --bg", "#0d6efd", "#f4f6f9", "#0b5ed7", "#f4f6f9", 3.0),
    ("Focus indicator vs white", "#86b7fe", "#ffffff", "#0a58ca", "#ffffff", 3.0),
    ("Focus indicator vs --bg", "#86b7fe", "#f4f6f9", "#0a58ca", "#f4f6f9", 3.0),
    ("Focus indicator vs filter panel #f0f2f5", "#86b7fe", "#f0f2f5", "#0a58ca", "#f0f2f5", 3.0),
    ("Focus indicator vs #f8f9fa", "#86b7fe", "#f8f9fa", "#0a58ca", "#f8f9fa", 3.0),
    ("Focus indicator vs input border --line-strong", "#86b7fe", "#d6dbe1", "#0a58ca", "#d6dbe1", 3.0),
    ("Focus indicator in top bar vs --nav", "#86b7fe", "#212529", "#ffffff", "#212529", 3.0),
]


def main():
    failures = 0
    print("| Pair (foreground / background) | Old | Old ratio | New | New ratio | Needed | New |")
    print("|---|---|---|---|---|---|---|")
    for use, fo, bo, fn, bn, need in PAIRS:
        old, new = ratio(fo, bo), ratio(fn, bn)
        ok = new >= need
        failures += 0 if ok else 1
        print(f"| {use} | `{fo}` / `{bo}` | {old:.2f}{'' if old >= need else ' (fail)'} "
              f"| `{fn}` / `{bn}` | {new:.2f} | {need:g}:1 | {'pass' if ok else 'FAIL'} |")
    return failures


if __name__ == "__main__":
    sys.exit(main())
