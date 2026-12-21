# qnop-ui

Frontend commands (run in `qnop-ui/` after `pnpm install`; scripts are in `package.json`):

- `pnpm generate:api` regenerates the typed API client with openapi-generator-cli and **needs a JDK on PATH**. `dev`, `build` and `typecheck` run it first; run it yourself before `test:run` on a fresh checkout, because the tests import the generated client.
- `pnpm test` is vitest in watch mode; use `pnpm test:run` for a one-shot run.
- `pnpm format:check` (prettier) is a separate CI gate from `pnpm lint` (eslint) — run both before pushing.
