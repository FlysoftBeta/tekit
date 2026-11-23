import { builtinModules } from 'node:module';
import { defineConfig } from 'vite';

const external = new Set([
    ...builtinModules,
    ...builtinModules.map((name) => `node:${name}`),
]);

export default defineConfig({
    ssr: {
        noExternal: true,
    },
    build: {
        outDir: 'release',
        emptyOutDir: true,
        target: 'node18',
        minify: false,
        sourcemap: false,
        ssr: true,
        commonjsOptions: {
            include: [/node_modules/, /\/src\//],
            transformMixedEsModules: true,
        },
        rollupOptions: {
            input: {
                catalog: 'catalog/src/index.js',
                network: 'network/src/index.js',
                installer: 'installer/src/index.js',
            },
            external: [...external],
            output: {
                format: 'cjs',
                entryFileNames: '[name]/index.cjs',
                chunkFileNames: 'chunks/[name]-[hash].cjs',
            },
        },
    },
});
