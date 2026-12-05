import { join } from 'node:path'
import tailwindcss from '@tailwindcss/vite'
import { BUILT_HTML_REPORT_FILE, checkBuiltHtml } from './tools/built-html-check'
import { bundledPackages } from './tools/bundled-packages'

const backendPort = process.env.JCLAW_BACKEND_PORT || '9000'
const backendUrl = `http://localhost:${backendPort}`

// https://nuxt.com/docs/api/configuration/nuxt-config
export default defineNuxtConfig({

  modules: ['shadcn-nuxt', '@nuxt/eslint'],
  ssr: false,

  devtools: { enabled: true },

  // Document-level a11y defaults + favicons. `lang` so screen readers
  // pronounce content correctly, a non-empty `<title>` so tab/history
  // labels aren't blank, and the full RealFaviconGenerator link set so
  // iOS home-screen, Android PWA, and desktop browser tabs all resolve
  // their native sizes. Favicon files live in `public/` (served as-is
  // at the site root); the backend builds /site.webmanifest.
  app: {
    head: {
      htmlAttrs: { lang: 'en' },
      title: 'JClaw',
      link: [
        { rel: 'icon', type: 'image/x-icon', href: '/favicon.ico' },
        { rel: 'icon', type: 'image/png', sizes: '32x32', href: '/favicon-32x32.png' },
        { rel: 'icon', type: 'image/png', sizes: '16x16', href: '/favicon-16x16.png' },
        { rel: 'apple-touch-icon', sizes: '180x180', href: '/apple-touch-icon.png' },
        { rel: 'manifest', href: '/site.webmanifest' },
      ],
    },
  },

  css: [
    '~/assets/css/tailwind.css',
    'katex/dist/katex.min.css',
    '~/assets/css/prose-chat.css',
    '~/assets/css/markdown-lists.css',
    'driver.js/dist/driver.css',
    '~/assets/css/driver-theme.css',
  ],

  // Proxy API requests in production (SSR mode)
  routeRules: {
    '/api/**': { proxy: `${backendUrl}/api/**` },
  },

  // NOTE: do NOT add `experimental.payloadExtraction` here. @nuxt/schema's
  // resolver hardcodes it to false whenever `ssr === false`, so any value set
  // in SPA mode is stripped before it can take effect. (Nuxt 4.4.2 then also
  // warned "Payload extraction is recommended" on every generate; since 4.5
  // nitro-server gates that warning on `ssr`, so it no longer fires here.)

  compatibilityDate: '2026-04-16',

  // Proxy API requests to the Play backend during development
  nitro: {
    devProxy: {
      '/api': {
        target: `${backendUrl}/api`,
        changeOrigin: true,
      },
      '/site.webmanifest': {
        target: `${backendUrl}/site.webmanifest`,
        changeOrigin: true,
      },
    },
    // ssr: false adds /index.html beside /, both write index.html at the same moment, and 8 of 10 builds came out with
    // the two documents spliced into one file (JF-600). / alone writes the same page.
    prerender: { ignore: [/^\/index\.html$/] },
    // Silence a cosmetic Rolldown warning from @nuxt/nitro-server's generated
    // h3.mjs re-export glue: it re-exports h3 symbols (H3Error, getCookie, ...)
    // the local module never uses, which Rolldown flags as unused external
    // imports. Third-party code, harmless — drop once Nitro's codegen is fixed.
    //
    // The first test restates Nitro's own onwarn (nitropack dist/rollup,
    // getRollupConfig): a user onwarn replaces it outright rather than
    // chaining, so without this Nitro's internal module cycles print as three
    // "Circular dependency" warnings on every build.
    rollupConfig: {
      onwarn(warning, defaultHandler) {
        if (['CIRCULAR_DEPENDENCY', 'EVAL'].includes(warning.code ?? '')
          || warning.message?.includes('Unsupported source map comment')) return
        if (warning.message?.includes('imported from external module')
          && warning.message?.includes('h3')) return
        defaultHandler(warning)
      },
    },
  },

  vite: {
    plugins: [tailwindcss(), bundledPackages()],
    build: {
      // 3Dmol ships as one pre-minified 593 kB file that cannot be split; it loads only when a structure fence is drawn.
      chunkSizeWarningLimit: 600,
      rolldownOptions: {
        // Times Nuxt's and Tailwind's own plugin hooks, which nothing in this repo can tune.
        checks: { bundlerTimings: false },
        onwarn(warning, defaultHandler) {
          // 3Dmol's one eval is its string-callback helper; load3Dmol disarms the autoloader that could reach it.
          if (warning.code === 'EVAL' && warning.id?.includes('/3dmol/')) return
          defaultHandler(warning)
        },
      },
    },
    // The User Guide imports `docs/user-guide/*.md?raw` so the
    // canonical operator-facing copy can live next to the rest of the
    // repo's docs. Vite's default fs.allow root is the frontend/ folder;
    // widen it one level to the repo root so those imports resolve.
    server: {
      fs: {
        allow: ['..'],
      },
    },
    // Pre-bundle deps Vite otherwise discovers at runtime on the first
    // page load — avoids the "Vite discovered new dependencies" reload
    // that makes cold `pnpm dev` starts (and container restarts) flicker.
    // Keep in sync with the runtime-discovery log in dev output: these are
    // imported by shadcn-nuxt components + the chat-page markdown pipeline.
    optimizeDeps: {
      include: [
        'reka-ui',
        '@lucide/vue',
        '@vueuse/core',
        'clsx',
        'tailwind-merge',
        'class-variance-authority',
        'marked',
        'dompurify',
        'driver.js',
      ],
    },
  },

  hooks: {
    'nitro:init'(nitro) {
      nitro.hooks.hook('prerender:done', ({ prerenderedRoutes }) =>
        checkBuiltHtml(nitro.options.output.publicDir, join(nitro.options.rootDir, BUILT_HTML_REPORT_FILE), prerenderedRoutes))
    },
  },

  // @nuxt/eslint: stylistic rules double as the formatter (Prettier replacement).
  // Keep overrides minimal — module defaults are sensible for Nuxt 4.
  eslint: {
    config: {
      stylistic: true,
    },
  },

  shadcn: {
    prefix: '',
    componentDir: './components/ui',
  },
})
