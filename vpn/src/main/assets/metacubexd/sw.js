// The files are served from the device, so no worker may cache them across App updates. This
// replaces the yacd worker registered at the same URL on upgraded devices.
self.addEventListener('install', () => self.skipWaiting())

self.addEventListener('activate', (event) => {
  event.waitUntil(
    (async () => {
      const keys = await caches.keys()
      await Promise.all(keys.map((key) => caches.delete(key)))
      await self.registration.unregister()
      // Reload only pages that could have come from a cache; index.html registers this file again.
      if (keys.length > 0) {
        const pages = await self.clients.matchAll({ type: 'window', includeUncontrolled: true })
        await Promise.all(pages.map((page) => page.navigate(page.url)))
      }
    })(),
  )
})
