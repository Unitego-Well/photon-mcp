import { defineConfig } from "tsup";

const nodeBuiltins = [
  "assert", "buffer", "child_process", "cluster", "console", "constants",
  "crypto", "dgram", "dns", "domain", "events", "fs", "http", "http2",
  "https", "module", "net", "os", "path", "perf_hooks", "process", "punycode",
  "querystring", "readline", "repl", "stream", "string_decoder", "sys",
  "timers", "tls", "tty", "url", "util", "v8", "vm", "worker_threads", "zlib",
];

function patchNodePrefixPlugin() {
  return {
    name: "patch-node-prefix",
    setup(build: any) {
      build.onEnd((result: any) => {
        for (const file of result.outputFiles ?? []) {
          let text = file.text;
          for (const mod of nodeBuiltins) {
            text = text.replace(
              new RegExp(`(from\\s*["'])${mod}(["'])`, "g"),
              `$1node:${mod}$2`
            );
          }
          file.contents = new TextEncoder().encode(text);
        }
      });
    },
  };
}

export default defineConfig([
    {
        entry: ["scripts/check-effect-tools.mjs", "scripts/check-resource-round-trips.mjs", "scripts/create-reference-effects.mjs", "scripts/report-resource-acceptance.mjs"],
        outDir: "consumer-bridge/scripts",
        splitting: false,
        banner: {js: 'import { createRequire } from "node:module"; const require = createRequire(import.meta.url);'},
        format: ["esm"],
        outExtension: () => ({js: ".mjs"}),
        dts: false,
        clean: true,
        shims: true,
        platform: "node",
        target: "node20",
        noExternal: [/.*/],
        esbuildPlugins: [patchNodePrefixPlugin()],
    },
  {
    entry: ["src/cli.ts"],
    format: ["esm"],
    splitting: false,
    dts: false,
    clean: true,
    shims: true,
    banner: {js: '#!/usr/bin/env node\nimport { createRequire } from "node:module"; const require = createRequire(import.meta.url);'},
    platform: "node",
    target: "node20",
    noExternal: [/.*/],
    esbuildPlugins: [patchNodePrefixPlugin()],
  },
]);
