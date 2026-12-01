import { defineConfig } from 'vite';

/**
 * 独立构建应用内悬浮 AI 助手单文件 IIFE（产出到 dist/cloud/assistant.js）：
 * 零侵入注入预览与发布站点，与主站打包解耦，Shadow DOM 完全样式隔离。
 */
export default defineConfig({
  publicDir: false,
  build: {
    outDir: 'dist/cloud',
    emptyOutDir: false,
    lib: {
      entry: 'src/assistant/entry.ts',
      name: 'PallasAppAssistant',
      formats: ['iife'],
      fileName: () => 'assistant.js',
    },
  },
});
