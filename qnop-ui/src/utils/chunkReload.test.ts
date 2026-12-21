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

import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  CHUNK_RELOAD_BUDGET,
  CHUNK_RELOAD_KEY,
  CHUNK_RELOAD_WINDOW_MS,
  installBrowserChunkReloadGuard,
  installChunkReloadGuard,
} from './chunkReload';

const NOW = 1_000_000;

function memoryStorage(): Storage {
  const data = new Map<string, string>();
  return {
    get length() {
      return data.size;
    },
    clear: () => data.clear(),
    getItem: (key) => data.get(key) ?? null,
    key: (index) => [...data.keys()][index] ?? null,
    removeItem: (key) => void data.delete(key),
    setItem: (key, value) => void data.set(key, value),
  };
}

function setup(
  options: { storage?: () => Storage; now?: () => number; online?: () => boolean } = {},
) {
  const target = new EventTarget();
  const reload = vi.fn();
  const storage = memoryStorage();
  const uninstall = installChunkReloadGuard({
    target,
    storage: options.storage ?? (() => storage),
    reload,
    now: options.now ?? (() => NOW),
    online: options.online ?? (() => true),
  });
  const fire = () => {
    const event = new Event('vite:preloadError', { cancelable: true });
    target.dispatchEvent(event);
    return event;
  };
  return { reload, storage, fire, uninstall };
}

/** Earlier automatic reloads, as a previous page of this tab stored them. */
function previousReloads(storage: Storage, ...ages: number[]) {
  storage.setItem(CHUNK_RELOAD_KEY, JSON.stringify(ages.map((age) => NOW - age)));
}

describe('installChunkReloadGuard', () => {
  it('reloads when a chunk fails to load and leaves the error to its normal path', () => {
    const { reload, storage, fire } = setup();

    const event = fire();

    expect(reload).toHaveBeenCalledTimes(1);
    expect(event.defaultPrevented).toBe(false);
    expect(JSON.parse(storage.getItem(CHUNK_RELOAD_KEY) ?? '')).toEqual([NOW]);
  });

  it('reloads only once for several failures of the same page', () => {
    const { reload, storage, fire } = setup();

    fire();
    fire();
    fire();

    expect(reload).toHaveBeenCalledTimes(1);
    expect(JSON.parse(storage.getItem(CHUNK_RELOAD_KEY) ?? '')).toEqual([NOW]);
  });

  it('retries on a reloaded page that hit a mismatched instance again', () => {
    const { reload, storage, fire } = setup();
    previousReloads(storage, 500);

    fire();

    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('stops reloading once the budget within the window is spent', () => {
    const { reload, storage, fire } = setup();
    previousReloads(
      storage,
      ...Array.from({ length: CHUNK_RELOAD_BUDGET }, (_, i) => (i + 1) * 1_000),
    );

    fire();

    expect(reload).not.toHaveBeenCalled();
  });

  it('forgets reloads older than the window', () => {
    const { reload, storage, fire } = setup();
    previousReloads(
      storage,
      ...Array.from({ length: CHUNK_RELOAD_BUDGET }, () => CHUNK_RELOAD_WINDOW_MS),
    );

    fire();

    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('treats reloads stamped in the future as stale', () => {
    const { reload, storage, fire } = setup();
    previousReloads(storage, ...Array.from({ length: CHUNK_RELOAD_BUDGET }, () => -60_000));

    fire();

    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('ignores an unreadable stored value as if none were stored', () => {
    const { reload, storage, fire } = setup();
    storage.setItem(CHUNK_RELOAD_KEY, 'garbage');

    fire();

    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('does not reload while the browser is offline', () => {
    const { reload, storage, fire } = setup({ online: () => false });

    fire();

    expect(reload).not.toHaveBeenCalled();
    expect(storage.getItem(CHUNK_RELOAD_KEY)).toBeNull();
  });

  it('does not reload when session storage is unavailable', () => {
    const { reload, fire } = setup({
      storage: () => {
        throw new DOMException('blocked', 'SecurityError');
      },
    });

    const event = fire();

    expect(reload).not.toHaveBeenCalled();
    expect(event.defaultPrevented).toBe(false);
  });

  it('does not reload when the record cannot be written', () => {
    const storage = memoryStorage();
    storage.setItem = () => {
      throw new DOMException('full', 'QuotaExceededError');
    };
    const { reload, fire } = setup({ storage: () => storage });

    fire();

    expect(reload).not.toHaveBeenCalled();
  });

  it('stops listening once uninstalled', () => {
    const { reload, fire, uninstall } = setup();

    uninstall();
    fire();

    expect(reload).not.toHaveBeenCalled();
  });
});

describe('installBrowserChunkReloadGuard', () => {
  let uninstall: (() => void) | undefined;

  afterEach(() => {
    uninstall?.();
    window.sessionStorage.clear();
  });

  it('listens on the window and records the reload in session storage', () => {
    // jsdom cannot reload; it reports that as "not implemented" instead of navigating.
    const errors = vi.spyOn(console, 'error').mockImplementation(() => {});
    uninstall = installBrowserChunkReloadGuard();

    window.dispatchEvent(new Event('vite:preloadError', { cancelable: true }));

    expect(JSON.parse(window.sessionStorage.getItem(CHUNK_RELOAD_KEY) ?? '[]')).toHaveLength(1);
    errors.mockRestore();
  });
});
