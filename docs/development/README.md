# Developer guide

How to change Switchyard's code, tests and specs; one page per topic, so you read only what your change needs.
The [architecture guide](../architecture.md) explains how Switchyard works, and [`.spec/`](../../.spec) holds the requirements and decisions.

| Page | Read it when |
|---|---|
| [Code map](code-map.md) | You touch code you have not worked on, and need its module and package. |
| [Testing](testing.md) | You add, change or remove a test. |
| [Pitfalls](pitfalls.md) | You change capture, apply or the tests' environment. |
| [Keeping the documents current](keeping-docs-current.md) | Your change is visible to users or operators, or you finish a task or a feature. |
| [Release notes template](release-notes-template.md) | You start the notes of the next release, or wonder where a line goes. |
| [Researching Keycloak's internals](keycloak-research.md) | Your change depends on how Keycloak behaves inside, or a new Keycloak version comes out. |
| [Recipe: a new item type](recipes/new-item-type.md) | You replicate a new kind of data. |
| [Recipe: a new endpoint, status code or refusal of the proxy](recipes/new-proxy-endpoint.md) | You add something the proxy answers or reports. |
| [Recipe: a new option](recipes/new-option.md) | You add an option to the extension or the proxy. |
| [Recipe: a new supported Keycloak minor release](recipes/new-keycloak-minor.md) | You add or drop a Keycloak version. |
| [Recipe: a new requirement or decision](recipes/new-requirement.md) | You add, restate or withdraw an ID in `.spec/`. |

The [roadmap](../../.spec/roadmap.md) says what comes when, and [CONTRIBUTING.md](../../CONTRIBUTING.md) has the commands to build, test and check.
