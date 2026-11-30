import { defineConfig } from "vite";
import react from "@vitejs/plugin-react";
import path from "node:path";

const stub = (name) => path.resolve(`src/stubs/${name}`);

export default defineConfig({
  plugins: [react()],
  define: {
    "process.env.NODE_ENV": JSON.stringify("production")
  },
  resolve: {
    // CopilotKit → streamdown pulls mermaid + katex (~tens of MB). Not used in banking chat.
    alias: [
      { find: /^mermaid$/, replacement: stub("mermaid.js") },
      { find: /^mermaid\/.*/, replacement: stub("mermaid.js") },
      { find: /^katex$/, replacement: stub("katex.js") },
      { find: /^katex\/dist\/katex(\.min)?\.css$/, replacement: stub("empty.css") },
      { find: /^katex\/.*/, replacement: stub("katex.js") },
      { find: /^rehype-katex$/, replacement: stub("rehype-katex.js") }
    ]
  },
  // IIFE + minifyIdentifiers collides with fast-json-patch's preminified `var YW`.
  esbuild: {
    minifyIdentifiers: false
  },
  build: {
    lib: {
      entry: path.resolve("src/mba-copilot.jsx"),
      name: "MbaCopilotBundle",
      formats: ["iife"],
      fileName: () => "mba-copilot.js"
    },
    // 直接输出到调试前端的静态目录（fontend/agui），无需再手动拷贝
    outDir: path.resolve("../agui"),
    emptyOutDir: true,
    sourcemap: false,
    cssCodeSplit: false,
    target: "es2020",
    minify: "esbuild",
    rollupOptions: {
      output: {
        exports: "named",
        inlineDynamicImports: true,
        assetFileNames: "mba-copilot.[ext]"
      }
    }
  }
});
