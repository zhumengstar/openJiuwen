import js from '@eslint/js'
import pluginVue from 'eslint-plugin-vue'
import tseslint from 'typescript-eslint'
import globals from 'globals'

export default tseslint.config(
  { ignores: ['dist/**', 'node_modules/**'] },
  js.configs.recommended,
  // 浏览器运行环境（URLSearchParams/fetch/TextDecoder 等）
  { languageOptions: { globals: { ...globals.browser } } },
  // TS 规则只作用于 .ts/.mts/.cts（不得覆盖 .vue 的 vue-eslint-parser）
  ...tseslint.configs.recommended.map((c) => ({ ...c, files: ['**/*.ts', '**/*.mts', '**/*.cts'] })),
  // essential（错误预防级）：布局风格类规则由现有代码风格自洽，不在此强制
  pluginVue.configs['flat/essential'],
  {
    files: ['**/*.vue'],
    languageOptions: {
      parserOptions: { parser: tseslint.parser }
    }
  },
  {
    files: ['**/*.ts', '**/*.mts', '**/*.cts', '**/*.vue'],
    plugins: { '@typescript-eslint': tseslint.plugin },
    rules: {
      // 渐进接入：先保证 0 error 基线，不与 vue-tsc 重复强制类型规则
      '@typescript-eslint/no-explicit-any': 'off',
      '@typescript-eslint/no-unused-vars': ['warn', { argsIgnorePattern: '^_', varsIgnorePattern: '^_' }],
      'vue/multi-word-component-names': 'off'
    }
  }
)
