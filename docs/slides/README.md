# Switchyard's slide decks

The decks are Markdown files for [Slidev](https://sli.dev/), so they change like the rest of the docs. <!-- R-SLD-1, R-SLD-10 -->
Their rules for content and style are in the [slides capability](../../.spec/capabilities/slides.md); this page says how to follow them.

| Deck | Length | Audience |
| --- | --- | --- |
| [`pitch.md`](pitch.md) | 3 minutes | Anyone who runs Keycloak, as an elevator pitch |
| [`conference.md`](conference.md) | 26 minutes with a live demo, plus questions | Keycloak administrators and developers at a conference: today's upgrade, the mechanics, the way back |
| [`decision-makers.md`](decision-makers.md) | 13 minutes, plus questions | Those who approve a Keycloak upgrade: risk, effort, fit and evidence |
| [`slide-types.md`](slide-types.md) | — | Authors: the gallery of slide types, each with when to use it in its notes |

Preview the presentation decks on the [Switchyard website](https://www.switchyard-for-keycloak.org/slides/).
The website shows the version from the `main` branch.

## Present a deck

You need Node.js with npm.

```bash
cd docs/slides
npm start
```

`npm start` lists the decks, asks which one to present, runs `npm ci` the first time and starts Slidev.
To skip the question, name the deck, and add Slidev's options after it, for example `npm start -- conference --port 3031` to present a second deck next to the first.

The browser opens the deck; press `o` for the overview and open the presenter view with the speaker notes from the menu at the bottom left.
The moon button in the menu switches between the light mode, for projectors and print, and the dark mode, for dim rooms and screen recordings; the deck starts in the browser's mode.
`npm run export` asks the same way and writes the deck's PDF to `dist/switchyard-<deck>-<title>.pdf`, which git ignores, such as `dist/switchyard-pitch-upgrade-and-roll-back-keycloak-while-your-users-stay-logged-in.pdf`; `npm run export -- pitch --dark` writes the same name with `-dark` before `.pdf`.
The footer shows the date and commit of the slides' last change, with `(modified)` while you have uncommitted changes in `docs/slides/`, so a shared PDF tells which version it is.

## What is where

| Path | Contents |
| --- | --- |
| `*.md` | One deck per file |
| [`deck.mjs`](deck.mjs) | The script behind `npm start` and `npm run export`, which asks for the deck |
| [`shared/`](shared) | Slides that several decks include with `src:` |
| [`brand/`](brand) | Switchyard's look as a local Slidev addon: the fonts, the colors, the header and footer, the `agenda` layout, the logo, screenshot and diagram components and the Mermaid theme |
| [`.markdownlint.jsonc`](.markdownlint.jsonc) | The Markdown rules relaxed for Slidev's syntax, each with its reason |

A deck uses the look with `addons: ["@/brand"]` in its first front matter.
The logos come from [`docs/logo`](../logo/README.md); use `<SwitchyardLogo />` instead of an image link, so the logo follows the deck's mode rather than the browser's.
Colors come from the CSS variables in `brand/styles/index.css`, which set both modes; diagrams mark the clusters with `class blue blue` and `class green green` and get their colors from there.
A slide with `section:` in its front matter gets the header and the footer; the title and the last slide leave it out.

## Slide types

Pick the type that fits the slide's idea; [`slide-types.md`](slide-types.md) shows each in both modes.
A new type needs a semantic anchor and joins the theme, the gallery and this list in the same change, as the [capability's Style section](../../.spec/capabilities/slides.md#style) says. <!-- R-SLD-14 -->

| Type | Use | How | Anchor |
| --- | --- | --- | --- |
| Agenda | Where the talk stands, before each act or argument | `layout: agenda` and a title; it lists the `section` of each slide with `agenda: true`, followed by its `question` if it has one; repeated before each act, it fills the circle of the next one, shown once it fills none; a deck marks a shared slide in its `src:` front matter | Three-Act Structure, Pyramid Principle |
| Recap | What the audience was told, before the call to action | `layout: agenda` with `recap: true` and the deck's answer as the title; it lists each act with the `answer` from its slide's front matter in place of the question | Pyramid Principle |
| Section | An act's opening, its question | `layout: section` with `agenda: true`, `section:` naming the act, `question:` and `answer:` for the agenda and the recap, the question as the title and one line below | Three-Act Structure |
| Bullet list | A few points of equal weight | Markdown list | — |
| Statement | The one point to remember, or a big number | `layout: statement`, a title and one short line | — |
| Comparison | Today against Switchyard | `sy-compare` with two `div`s, each a `###` label and a list of the same length | — |
| Bento grid | Several items of unequal weight | `sy-bento` with `sy-tile` divs, spanned by `sy-tile-wide`, `sy-tile-tall` or `sy-tile-hero` | Bento Grid, with Gestalt's proximity and similarity |
| Categories | Items that fall into groups | `sy-cats` with a `div` per group, each a `###` label and a list | — |
| Cards and notes | The main text with what qualifies it | `sy-cols` with a `sy-card`; `sy-note` below | — |
| Timeline | Steps in order, with their durations | `sy-timeline` around a numbered list | — |
| Code | What an operator types | A code block, short and shortened | — |
| Annotated code | Code that needs a why | `sy-code-note` with a code block whose lines `{1,2}` are highlighted and a `sy-note` | Tufte style |
| Wide screenshot | A time series that needs the slide's width | `sy-shot` with `<Screenshot src="screenshots/NAME.webp" alt="…" />` and one line below | Tufte style |
| Screenshot with notes | A square panel that needs a why | `sy-shot-note` with a `Screenshot` and a `sy-note` | Tufte style |
| Two screenshots with notes | A before and an after, such as the account console on BLUE and on GREEN | `sy-shot-note` with a `sy-shot-pair` of two `Screenshot`s above each other, and a `sy-note` | Tufte style |
| Overview | Which cluster is active and which way the changes flow, with a click for the switch | `<HowItWorks />` in `sy-hiw-cols` with the steps as `sy-hiw-step`s beside it, on the shared slide with `clicks: 1`; an exception to Mermaid | — |
| Diagram | How the parts connect | Mermaid, with `class blue blue` and `class green green` | — |
| Cycle of the switch | BLUE to GREEN and back, step by step | `<SwitchCycle />` with `clicks: 4` in the slide's front matter; each click moves one step; an exception to Mermaid | — |
| Proxy's queue | One batch numbered and delivered in order; the queue spilling to disk | `<ProxyQueue />` and `<ProxySpill />`, the second growing the first; exceptions to Mermaid | — |

A pictogram is a Noto emoji as an SVG, `<noto-NAME class="sy-icon" />`, before the label it illustrates; the [capability](../../.spec/capabilities/slides.md#style) says where emojis are allowed, and the docs job checks the decision makers' deck for them. <!-- R-SLD-14 -->
Find the names on [icones.js.org](https://icones.js.org/collection/noto); the build bundles only those a deck uses.

A screenshot is one panel, not a dashboard, in `public/screenshots/` as two files, `NAME-light.webp` and `NAME-dark.webp`; `Screenshot` takes `NAME.webp` and shows the file of the deck's mode, framed like the tiles; `bare` leaves the frame out for an image that has its own, such as a Grafana panel.
The alt text says what the panel shows, for a screen reader.

## Write a slide

- One sentence per line, as in the other docs.
- Keep the font size the same on every slide; shorten the text instead.
- Put what the speaker says in the notes, an HTML comment at the end of the slide. <!-- R-SLD-7 -->
- End the notes of each section's first slide with a rule (`***`) and the time by which the speaker should reach it, such as `**By 4:30**`; the last slide adds the end time.
- Run `dev/ci.sh docs` before you commit; it checks the decks' Markdown and links like the other docs.
- Run `dev/ci.sh slides` after a change of a deck or the theme; it builds each deck and exports it in both modes, as CI does.

## Review a deck

Review a deck before it is accepted, and again after a big change, from each of the perspectives below, as each finds what the others miss.
Review the slides exported in both modes, as the live preview can be stale; after a change of the theme, clear Vite's cache in `node_modules/.vite` first.
Name the anchor of each finding, rank the findings by the difference they make, and change only those that make one, so the deck does not churn.
Check the wording against Plain Language (ISO 24495), the facts against the Curse of Knowledge, the caveats with a Premortem, and the design against the Gestalt Principles, Tufte Style, the Bento Grid and WCAG 2.2 AA.
When a review finds a gap the questions miss, add its question here.

- **Message**, as marketing reviews it:
  - Does the title slide name the audience, and does the problem's headline state the pain rather than describe today's process, with the cause after it and quieter?
  - Is the claim exact about its scope, such as minor and major upgrades, as patch releases already update without downtime?
  - Does the deck show the full value, such as everything Switchyard syncs, rather than the first item that comes to mind?
  - Is each claim backed by what the docs and the CI show, such as the tested upgrade paths and the call that switches?
  - Are the caveats, such as the freeze, visible but quieter than the benefits?
  - Does the deck answer the question the audience asks next, such as how long an upgrade takes, and where the decisions and the point of no return are?
  - Does it end with one call to action and an invitation for feedback?
  - Does it state the project's status, such as a preview, so the audience does not assume it is ready for production (Premortem)?
  - Does each slide carry one idea, with a caveat stated once, on the slide where it is quietest, rather than as a card beside the benefits?
- **Facts**, as the maintainer reviews them:
  - Does each fact, duration and step match the user docs, such as the timeline's phases and their durations?
  - Does each term name what it refers to, such as what the freeze covers, even when an earlier slide said it?
  - Does a claim name what it covers rather than promise everything, such as a rollback that keeps users' changes rather than every change?
  - Do the speaker notes explain each term the slide uses, such as the extension and the clone, for an audience that has read nothing before?
  - Does the slide use the audience's words rather than the project's, such as "tested end-to-end" rather than "tested in CI" (Curse of Knowledge)?
  - Does a range name every version it covers, so a listener on a version in between sees it included, such as "26.6, 26.7 and 26.8" rather than "26.6 to 26.8"?
  - Does a diagram show every flow a claim relies on, such as the changes going back to `BLUE` after the switch, which make the rollback keep them?
  - Does each word keep one meaning across the deck, such as one decision called go or no-go, and is each sentence unambiguous, such as users who change their profiles rather than users who "can be updated" (Plain Language)?
- **Design**:
  - Do the header, title, text and footer share one left and one right edge, does the first line start at the same height on every slide, and is the font size the same on all slides?
  - Does each short line fit on one line, with the text shortened rather than wrapped, and an explicit break where a wrap is needed, such as in a diagram's label?
  - Do the diagram, the logos and the cards fill their space and stay balanced, with the last slide mirroring the first?
  - Do both modes keep the contrast, the logos and the diagram's colors?
  - Do list-like elements, such as the timeline, put their markers and text where the bullets of the other slides do, measured on the rendered slides rather than judged by eye?
  - Does each note fit above the footer in both modes?
  - Does each slide's type fit its idea, and do consecutive slides vary their type rather than repeat bullet lists?
  - Does a bento grid's largest tile hold the most important item, with one idea per tile and not too much on one screen (Bento Grid)?
  - Does each emoji stand next to the word it illustrates, does the slide read the same without it, and does the deck's audience allow it?
  - Does a chart's range and scale show the value its caption cites, rather than letting an earlier peak flatten it?
- **Presenter**:
  - Does the last time mark in the speaker notes match the deck's length in the table above, which the title and the footer repeat, and does it stay within the capability's target length for the deck?
  - Can a presenter who has not followed the history give the deck from the notes alone?
  - Do the notes answer the objections a premortem predicts, such as Keycloak's rolling updates, the proxy as a single point of failure, and whether a rollback is a downgrade?
  - Does each step the demo slide promises have its fallback screenshot, such as the change on GREEN that the rollback keeps?
- **Source**:
  - Is the Markdown free of theme settings, with the look in `docs/slides/brand/`, and do the docs job's lint and link check pass?
