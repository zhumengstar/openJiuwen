<script setup>
import { RouterView } from 'vue-router'
</script>

<template>
  <RouterView />
</template>

<style>
/* FEAT-20261023-24：全局基础样式由 styles/tokens.css 提供（品牌 Token）；
   此处仅保留应用挂载高度。 */
#app { height: 100vh; }
</style>
