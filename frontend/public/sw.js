/* global self, URL, fetch, caches, Response */

/**
 * ISS-48 — Offline application shell.
 *
 * Static production assets are prepared by the POS while online.
 * API responses and payment requests are never cached.
 */

const CACHE_NAME = "pulsevenue-shell-v1";

self.addEventListener("install", (event) => {
    event.waitUntil(self.skipWaiting());
});

self.addEventListener("activate", (event) => {
    event.waitUntil(self.clients.claim());
});

self.addEventListener("fetch", (event) => {
    const request = event.request;
    const url = new URL(request.url);

    // Never intercept payment requests or backend API traffic.
    if (
        request.method !== "GET" ||
        url.origin !== self.location.origin ||
        url.pathname.startsWith("/api/")
    ) {
        return;
    }

    // Application navigation: network first, cached shell fallback.
    if (
        request.mode === "navigate" &&
        (
            url.pathname === "/" ||
            url.pathname === "/index.html"
        )
    ) {
        event.respondWith(
            (async () => {
                try {
                    const response = await fetch(request);

                    if (response.ok) {
                        return response;
                    }
                } catch {
                    // Network unavailable.
                }

                const cache = await caches.open(CACHE_NAME);
                const cached = await cache.match("/");

                return cached || Response.error();
            })()
        );

        return;
    }

    // Static Vite production assets and PulseVenue brand assets.
    if (
        url.pathname.startsWith("/assets/") ||
        url.pathname.startsWith("/pulsevenue-logo-")
    ) {
        event.respondWith(
            (async () => {
                const cache = await caches.open(CACHE_NAME);
                const cached = await cache.match(request);

                return cached || fetch(request);
            })()
        );
    }
});