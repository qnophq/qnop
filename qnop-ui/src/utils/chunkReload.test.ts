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

import { describe, expect, it, vi } from 'vitest';
import { CHUNK_RELOAD_KEY, CHUNK_RELOAD_WINDOW_MS, installChunkReloadGuard } from './chunkReload';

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

function setup(options: { storage?: () => Storage; now?: () => number } = {}) {
  const target = new EventTarget();
  const reload = vi.fn();
  const storage = memoryStorage();
  const uninstall = installChunkReloadGuard({
    target,
    storage: options.storage ?? (() => storage),
    reload,
    now: options.now ?? (() => 1_000_000),
  });
  const fire = () => {
    const event = new Event('vite:preloadError', { cancelable: true });
    target.dispatchEvent(event);
    return event;
  };
  return { reload, storage, fire, uninstall };
}

describe('installChunkReloadGuard', () => {
  it('reloads once when a chunk fails to load and leaves the error to its normal path', () => {
    const { reload, storage, fire } = setup();

    const event = fire();

    expect(reload).toHaveBeenCalledTimes(1);
    expect(event.defaultPrevented).toBe(false);
    expect(storage.getItem(CHUNK_RELOAD_KEY)).toBe('1000000');
  });

  it('does not reload again inside the window', () => {
    const { reload, storage, fire } = setup();
    storage.setItem(CHUNK_RELOAD_KEY, String(1_000_000 - CHUNK_RELOAD_WINDOW_MS + 1));

    const event = fire();

    expect(reload).not.toHaveBeenCalled();
    expect(event.defaultPrevented).toBe(false);
  });

  it('reloads again once the window has passed', () => {
    const { reload, storage, fire } = setup();
    storage.setItem(CHUNK_RELOAD_KEY, String(1_000_000 - CHUNK_RELOAD_WINDOW_MS));

    fire();

    expect(reload).toHaveBeenCalledTimes(1);
  });

  it('ignores an unreadable stored value as if none were stored', () => {
    const { reload, storage, fire } = setup();
    storage.setItem(CHUNK_RELOAD_KEY, 'garbage');

    fire();

    expect(reload).toHaveBeenCalledTimes(1);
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

  it('does not reload when the marker cannot be written', () => {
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
