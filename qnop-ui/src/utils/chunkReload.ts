/*
 * Copyright (c) 2026-present devtank42 GmbH
 *
 * This file is part of qnop (Qualified Notes on Papers).
 *
 * qnop is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option)
 * any later version.
 *
 * qnop is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with qnop. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-only
 */

/**
 * Recovers from a lazy chunk that is missing because another release answered (issue #1063).
 *
 * During a rolling update two releases serve side by side, and their content-hashed chunk names
 * differ. A page loaded from one release that fetches a lazy chunk from the other gets a 404 (the
 * server never answers a missing asset with the SPA page, #913), and Vite reports it as a
 * `vite:preloadError`. Reloading fetches a fresh `index.html` (served `no-store`) whose chunks
 * match, so the guard reloads once. It leaves the error alone, so
 * the error boundary shows it for the moment until the reload replaces the page.
 *
 * It reloads at most once per {@link CHUNK_RELOAD_WINDOW_MS}, remembered in session storage, so a
 * chunk that is really missing cannot loop the page. When storage is unavailable it never
 * reloads, for the same reason; the error then takes its normal path.
 */

export const CHUNK_RELOAD_KEY = 'qnop.chunkReloadAt';

/** A second failure within this time after an automatic reload is not retried. */
export const CHUNK_RELOAD_WINDOW_MS = 10_000;

export interface ChunkReloadEnvironment {
  target: EventTarget;
  storage: () => Storage;
  reload: () => void;
  now: () => number;
}

/** Installs the guard and returns a function that removes it. */
export function installChunkReloadGuard(env: ChunkReloadEnvironment): () => void {
  const onPreloadError = () => {
    // The event is never cancelled: cancelling resolves the failed import to undefined, which
    // would crash the lazy route's module mapping. The error takes its normal path to the route's
    // error boundary while the page reloads.
    if (markReload(env)) {
      env.reload();
    }
  };
  env.target.addEventListener('vite:preloadError', onPreloadError);
  return () => env.target.removeEventListener('vite:preloadError', onPreloadError);
}

/** Records this reload; false when one happened within the window or storage fails. */
function markReload(env: ChunkReloadEnvironment): boolean {
  try {
    const storage = env.storage();
    const now = env.now();
    const last = Number(storage.getItem(CHUNK_RELOAD_KEY));
    if (Number.isFinite(last) && last > 0 && now - last < CHUNK_RELOAD_WINDOW_MS) {
      return false;
    }
    storage.setItem(CHUNK_RELOAD_KEY, String(now));
    return true;
  } catch {
    return false;
  }
}

/** The guard for the running page. */
export function installBrowserChunkReloadGuard(): () => void {
  return installChunkReloadGuard({
    target: window,
    storage: () => window.sessionStorage,
    reload: () => window.location.reload(),
    now: () => Date.now(),
  });
}
