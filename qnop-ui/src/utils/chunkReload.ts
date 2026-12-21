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
 * match, so the guard reloads the page. It leaves the error itself alone, so the error boundary
 * shows it for the moment until the reload replaces the page.
 *
 * Behind a load balancer the reloaded page can come from the same mismatched instance again, so
 * the guard allows {@link CHUNK_RELOAD_BUDGET} automatic reloads per tab within
 * {@link CHUNK_RELOAD_WINDOW_MS}, remembered in session storage. Beyond that, or when storage is
 * unavailable, it does not reload, so a chunk that is really missing cannot loop the page. It also
 * does not reload while the browser reports being offline: that failure is not version skew, and a
 * reload would only replace the page, and its unsaved input, with the browser's offline error.
 */

export const CHUNK_RELOAD_KEY = 'qnop.chunkReloads';

/** Automatic reloads allowed per tab within {@link CHUNK_RELOAD_WINDOW_MS}. */
export const CHUNK_RELOAD_BUDGET = 3;

export const CHUNK_RELOAD_WINDOW_MS = 30_000;

export interface ChunkReloadEnvironment {
  target: EventTarget;
  storage: () => Storage;
  reload: () => void;
  now: () => number;
  online: () => boolean;
}

/** Installs the guard and returns a function that removes it. */
export function installChunkReloadGuard(env: ChunkReloadEnvironment): () => void {
  // One failed navigation can fire several events; the page is already going away after the
  // first reload, so the others must not spend the budget.
  let reloading = false;
  const onPreloadError = () => {
    // The event is never cancelled: cancelling resolves the failed import to undefined, which
    // would crash the lazy route's module mapping. The error takes its normal path to the route's
    // error boundary while the page reloads.
    if (!reloading && env.online() && claimReload(env)) {
      reloading = true;
      env.reload();
    }
  };
  env.target.addEventListener('vite:preloadError', onPreloadError);
  return () => env.target.removeEventListener('vite:preloadError', onPreloadError);
}

/** Records a reload if the budget allows one; false when it is spent or storage fails. */
function claimReload(env: ChunkReloadEnvironment): boolean {
  try {
    const storage = env.storage();
    const now = env.now();
    // Timestamps from the future (a clock set back) count as stale, not as recent.
    const recent = readTimestamps(storage.getItem(CHUNK_RELOAD_KEY)).filter(
      (at) => at <= now && now - at < CHUNK_RELOAD_WINDOW_MS,
    );
    if (recent.length >= CHUNK_RELOAD_BUDGET) {
      return false;
    }
    storage.setItem(CHUNK_RELOAD_KEY, JSON.stringify([...recent, now]));
    return true;
  } catch {
    return false;
  }
}

function readTimestamps(stored: string | null): number[] {
  if (stored === null) {
    return [];
  }
  try {
    const parsed: unknown = JSON.parse(stored);
    return Array.isArray(parsed)
      ? parsed.filter((at): at is number => typeof at === 'number' && Number.isFinite(at))
      : [];
  } catch {
    return [];
  }
}

/** The guard for the running page. */
export function installBrowserChunkReloadGuard(): () => void {
  return installChunkReloadGuard({
    target: window,
    storage: () => window.sessionStorage,
    reload: () => window.location.reload(),
    now: () => Date.now(),
    online: () => navigator.onLine !== false,
  });
}
