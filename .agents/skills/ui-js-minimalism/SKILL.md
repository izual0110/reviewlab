---
name: ui-js-minimalism
description: Use when designing, implementing, reviewing, or simplifying UI, HTML, CSS, or browser JavaScript in this project. Prefer plain, functional screens and minimal vanilla JS.
---

# Minimal UI and JavaScript

Start with the user's task. Show what they need to see, what they can do, and the result. A plain screen is fine. Do not fill empty space with decoration.

## UI

- Prefer native links, buttons, forms, lists, and tables. Use short, explicit labels. Skip redundant headings, instructions, and icons.
- Group related items with spacing and alignment. Reuse the system font, colors, and layout rules in `resources/public/style.css` before adding styles.
- Skip decorative cards, gradients, shadows, animations, and hover effects. Keep visible focus, clear interaction states, and readable contrast.
- Show errors and progress near the action. Prefer a short inline message to a toast or modal.

## JavaScript

- Use HTML and CSS first. For example, use `details` and `summary` to expand a section instead of writing a toggle handler.
- Follow `resources/public/app.js`: use browser APIs, direct event handlers, and small functions. Update only the affected elements.
- Keep one source of truth. If a checkbox already holds the value, read `checked` instead of maintaining a second flag.
- Do not add a framework, state store, or generic component layer for a single interaction.

Before finishing, remove anything the task does not need from your changes. Check keyboard use, narrow screens, and error states. Preserve existing behavior unless asked to change it.
