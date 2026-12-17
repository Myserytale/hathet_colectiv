import "@testing-library/jest-dom/vitest";
import "fake-indexeddb/auto";
import { cleanup } from "@testing-library/react";
import { afterEach } from "vitest";

// Node 25+ exposes an inert globalThis.localStorage object unless --localstorage-file is set;
// ensure a full Web Storage implementation is available on both Node 22 (CI) and Node 25+.
if (
  !globalThis.localStorage ||
  typeof globalThis.localStorage.getItem !== "function" ||
  typeof globalThis.localStorage.setItem !== "function" ||
  typeof globalThis.localStorage.clear !== "function"
) {
  const store = new Map();
  const memoryStorage = {
    get length() {
      return store.size;
    },
    clear() {
      store.clear();
    },
    getItem(key) {
      const k = String(key);
      return store.has(k) ? store.get(k) : null;
    },
    key(index) {
      return Array.from(store.keys())[index] ?? null;
    },
    removeItem(key) {
      store.delete(String(key));
    },
    setItem(key, value) {
      store.set(String(key), String(value));
    },
  };
  Object.defineProperty(globalThis, "localStorage", {
    value: memoryStorage,
    configurable: true,
    writable: true,
  });
  if (typeof window !== "undefined") {
    Object.defineProperty(window, "localStorage", {
      value: memoryStorage,
      configurable: true,
      writable: true,
    });
  }
}

export async function resetPosIndexedDb() {
  if (!globalThis.indexedDB) return;
  await new Promise((resolve) => {
    const req = globalThis.indexedDB.open("pulsevenue-pos", 1);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains("queue")) {
        db.createObjectStore("queue");
      }
    };
    req.onsuccess = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains("queue")) {
        db.close();
        resolve();
        return;
      }
      const tx = db.transaction("queue", "readwrite");
      tx.objectStore("queue").clear();
      tx.oncomplete = () => {
        db.close();
        resolve();
      };
      tx.onerror = () => {
        db.close();
        resolve();
      };
    };
    req.onerror = () => resolve();
  });
}

afterEach(async () => {
  cleanup();
  globalThis.localStorage.clear();
  await resetPosIndexedDb();
});
