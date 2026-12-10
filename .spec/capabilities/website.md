# Website

Status: living; started after the slides (`D-278`).

This is the current contract of Switchyard's website, [www.switchyard-for-keycloak.org](https://www.switchyard-for-keycloak.org).
The site lives in its own repository, [`ahus1/www.switchyard-for-keycloak.org`](https://github.com/ahus1/www.switchyard-for-keycloak.org), so a change to its look needs no release of Switchyard; its requirements live here, with the rest of the project's.
A requirement that no longer holds stays here with a note, such as "(withdrawn)" or "(replaced by `R-WEB-n`)".

## Goal

Someone who hears of Switchyard finds, on one scrolling page, what it does, how it works, what the switch looks like and where to try it, and reaches the repository, the sandbox and the slide decks from there (user input).
The page's text follows the pitch deck, so the two tell the same story.

Personas: the evaluator and the community evangelist, whose audience lands on the page after a talk.

## Scope

In scope:

- The landing page, a single page that scrolls, with animations that explain and links to the repository.
- The slide decks, built from the repository and published under `/slides/`.
- The build that fetches what the site takes from this repository.
- A summary for language models at `/llms.txt`, with the decks' Markdown.
- The request to rebuild the site when its inputs change in this repository.

Out of scope:

- The user docs as web pages; they follow as a step of their own, and the page's navigation gets its link then (user input).
- Analytics, cookies and anything that loads from another host.
- A blog and release announcements.

## Requirements

- **R-WEB-1** THE landing page SHALL be one HTML page that scrolls through the problem, how Switchyard works, the switch, the timeline of an upgrade and a call to try the sandbox, with links to the repository, the sandbox, the feedback page and the slide decks, and SHALL name the project Switchyard for Keycloak where a reader first meets it (`D-252`).
- **R-WEB-2** THE page's claims SHALL come from the pitch deck and the user docs and SHALL NOT add facts of their own; the text stays hand-written in the page, and a change to the pitch deck's facts changes the page in the same review (user input).
  Why: the pitch deck is Markdown for Slidev, and generating a page from it would tie the page's design to the deck's structure for text that changes rarely.
- **R-WEB-3** THE page SHALL be static HTML, CSS and a little JavaScript, with no framework and no build step of its own, and SHALL load everything from its own host: the fonts, the logos and the scripts are served by the site, so a visit sets no cookie and makes no request to another host.
- **R-WEB-4** THE page SHALL follow the browser's light or dark setting with the colors and fonts of the decks' theme, and SHALL work from a phone's width up.
- **R-WEB-5** THE page's animation SHALL explain and SHALL NOT loop in the hero: the hero shows the Y mark and no moving picture (user input), the cards and the timeline appear as the reader scrolls, and the diagram of the clusters changes with the step the reader is at.
  The heading of the how-it-works section and its diagram stay in view while the reader scrolls through the steps, so the reader sees what the diagram shows.
  The diagram's flow of changes between the clusters keeps moving, and every animation SHALL stop for a reader whose system asks for reduced motion.
  Why: a moving background pulls the eye from the headline; a first version had two diverging moving lanes and read as a mistake.
- **R-WEB-6** THE site SHALL publish the decks for the pitch, the decision makers and the conference under `/slides/<deck>/`, with a page at `/slides/` that lists them with their length and audience, and SHALL keep each deck's CC BY 4.0 licence (`R-SLD-13`).
  This delivers `R-SLD-12`, for the web pages; the PDFs follow when someone asks.
- **R-WEB-7** THE site's build SHALL take the logos, the fonts and the decks from this repository and SHALL NOT keep copies of them in the website's repository.
  The build clones the repository from `SWITCHYARD_REPO` at `SWITCHYARD_REF`, by default the GitHub repository at `main`, and a release tag pins the site to a release.
  The build fetches only that commit and only `docs/logo` and `docs/slides` (a shallow, sparse checkout); each deck's footer then shows the date and commit of that commit, which is enough for the website (user input) and differs from `R-SLD-16`, where it is the slides' last change.
  Why: the logos and the decks change in this repository, and a copy in the website's repository goes stale unnoticed.
- **R-WEB-8** THE build SHALL build each deck with an absolute base path of its own URL, `/slides/<deck>/`, because Slidev's router shows a not-found page under a subpath with the relative base that the decks' own build uses.
  Why: found by building the decks with the relative base under `/slides/pitch/`, which rendered Slidev's 404 page.
- **R-WEB-9** THE site SHALL ship the licence texts of the fonts it serves (the SIL Open Font License 1.1 for Barlow, Barlow Condensed and JetBrains Mono) with them, and SHALL state Keycloak's trademark and that the logo is not a Keycloak logo, as the README does.
- **R-WEB-10** THE website's repository SHALL let a contributor preview the site with `npm install`, `npm run build` and `npm start`, and its README SHALL explain these and the two variables of `R-WEB-7`.
- **R-WEB-11** THE landing page and the page that lists the decks SHALL link an imprint in their footer, for now the maintainer's, [www.ahus1.de/impressum](https://www.ahus1.de/impressum) (user input).
  Why: the website needs an imprint, and the project has no legal entity of its own yet.
- **R-WEB-12** THE site SHALL publish `/slides/third-party-notices.txt`, which lists each package that a deck's JavaScript bundle contains with its version, its licence and its licence text, SHALL link it from `/slides/`, and its build SHALL generate it from the bundles, and SHALL NOT publish source maps.
  Why: MIT, ISC and Apache-2.0 require the notice and the licence text to travel with the copies, and the minified bundles strip the notices.
  The check before publishing found 41 packages, all under MIT, ISC or Apache-2.0; `dompurify`, `elkjs`, `khroma` and `zigpty`, whose licences needed a look, are not in the decks' bundles.
- **R-WEB-13** THE landing page SHALL carry the Open Graph and Twitter card tags with the page's title, its description and its address, [www.switchyard-for-keycloak.org](https://www.switchyard-for-keycloak.org/) (user input), and a 1280 by 640 pixel card image, which the build renders from the wide logo of this repository.
  Why: social networks need an absolute image URL and do not show an SVG; rendering the card at build time keeps a copy of the logo out of the website's repository (`R-WEB-7`).
- **R-WEB-14** WHEN a visitor opens a slide's own address, such as `/slides/pitch/3`, THE site SHALL show that slide, and WHEN a visitor opens an address that does not exist, THE site SHALL show a not-found page in the layout of the start page, with a link back to it.
  Why: Slidev routes each slide as a path of its own, and Netlify reads only the root-level redirects, so the deck's own `_redirects` does not work and a shared link to a slide led to Netlify's 404.
  The `netlify.toml` rewrites each deck's paths to the deck's `index.html`.
- **R-WEB-15** WHEN a push to `main` changes `docs/logo/`, `docs/slides/` or the website workflow, THE repository SHALL request a Netlify build of the website, and SHALL report a missing hook or a failed request without exposing the hook's secret.
  The build hook's URL is a GitHub Actions repository secret, and the contributing guide says how to configure it and where to see the request and build results.
  The website still builds the ref configured by `SWITCHYARD_REF` (`R-WEB-7`); accepting a request does not guarantee that the build or deployment succeeds.
  Why: the website fetches these files from this repository, so a change here does not itself start a build there.
- **R-WEB-16** THE site SHALL publish `/llms.txt` in the format of [llms.txt](https://llmstxt.org/): a hand-written summary of what Switchyard does, the Keycloak versions it supports and the limits an evaluator needs to know, with links to the Markdown of the README, the PRFAQ, the operations guide and the architecture guide on GitHub first, and to each deck's Markdown second, which the build publishes from this repository at `/slides/<deck>.md` (user input).
  The summary follows `R-WEB-2`: its claims come from the pitch deck and the user docs, and a change to the pitch deck's facts changes it in the same review.
  Why: the decks are single-page apps, so a reader that does not run JavaScript, as most language-model tools do not, sees none of their text; the user docs hold the facts, and the decks condense them.
  Rejected: a summary that a language model generates at build time, which could state facts that no review saw (`R-WEB-2`); the decks' Markdown without the Vue components and layouts, which needs a converter for text that the speaker notes already make useful.

## Open

- The user docs as pages, and the navigation's link to them.

## Verification

The site has no automated test, as the docs have none (`C-15`); a review looks at the rendered page.

| Requirement | Verified by |
|---|---|
| `R-WEB-1`, `R-WEB-2` | Review, Facts perspective, against the pitch deck |
| `R-WEB-3` | Review of the page's network requests: none to another host |
| `R-WEB-4`, `R-WEB-5` | Screenshots in both modes and at 400 px and 1400 px; with reduced motion on |
| `R-WEB-6`, `R-WEB-8` | `npm run build`, then opening `/slides/` and each deck in the preview |
| `R-WEB-7` | `npm run build`; the deck footers show the fetched commit's date and commit |
| `R-WEB-9` | Review: `public/fonts/` after a build |
| `R-WEB-10` | Following the website's README on a clean checkout |
| `R-WEB-11` | Review: the footer of the landing page and of `/slides/` |
| `R-WEB-12` | `npm run build`; `/slides/third-party-notices.txt` lists the packages, and no `.map` file is in `public/` |
| `R-WEB-13` | `npm run build`: `public/img/social-card.png` is 1280 by 640 pixels; after the first deploy, a link preview shows the card |
| `R-WEB-14` | Open `/slides/pitch/3` and a made-up path after a deploy |
| `R-WEB-15` | A relevant push to `main` requests a build; an unrelated push does not; a missing hook or rejected request fails the workflow without exposing the hook |
| `R-WEB-16` | `npm run build`: `public/llms.txt` links resolve, and `public/slides/<deck>.md` exists for each deck; review of the summary, Facts perspective, against the pitch deck |

## History

- The landing page replaced a redirect to the repository, in the website's first commits of 2026-12-04.
- The licence check of the decks' bundles, before the site goes live, became the third-party notices (`R-WEB-12`).
- The slides' [capability](slides.md) holds the decks the site publishes.
