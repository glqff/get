<script setup lang="ts">
/**
 * GET 的标志：斜体 GET 字样，上下两道轨道弧线，右上角一颗四角星。
 * 颜色跟随当前配色：
 *   tone="surface"（默认，放在内容区的浅底 / 深底上）：字和弧线用品牌色，星用点缀色。
 *   tone="nav"（放在导航栏里）：字和弧线用导航栏的文字色，星用导航栏选中项的颜色（--logo-ink / --logo-star，随导航栏样式变）。
 *   tone="poster"（放在主色铺底的色块上，如登录页、海报）：字和弧线用压在主色上的文字色，星用搭配色。
 * size 是高度（px），宽度按比例来。
 */
withDefaults(defineProps<{ size?: number; tone?: 'surface' | 'nav' | 'poster' }>(), { size: 36, tone: 'surface' })
</script>

<template>
  <svg class="brand-mark" :class="'tone-' + tone" :height="size" :width="Math.round(size * 955 / 515)" viewBox="170 340 955 515" role="img" aria-label="GET">
    <g class="ink">
      <!-- 上下两道轨道弧线：下面那道是上面那道绕中心转半圈 -->
      <path d="M458 471C560 420 700 372 820 356C890 347 938 362 948 398C952 420 940 446 915 470C916 440 900 412 860 398C780 372 640 398 458 471Z" />
      <path d="M458 471C560 420 700 372 820 356C890 347 938 362 948 398C952 420 940 446 915 470C916 440 900 412 860 398C780 372 640 398 458 471Z" transform="rotate(180 592 598)" />
      <!-- G / E / T -->
      <path d="M436 484H318C240 484 186 530 179 600C173 662 205 710 262 710H338C398 710 446 672 462 569H330L306.5 625H392C386 644 370 654 346 654H276C246 654 232 630 237 600C243 566 270 540 322 540H412.5Z" />
      <path d="M540 484H755L731.5 540H516.5Z" />
      <path d="M504.3 569H719.3L695.8 625H480.8Z" />
      <path d="M468.6 654H683.6L660.1 710H445.1Z" />
      <path d="M782 484H1035L1011.5 540H962L890.6 710H808.6L880 540H758.5Z" />
    </g>
    <path class="star" d="M1057 366C1066 400 1082 416 1115 425C1082 434 1066 450 1057 486C1048 450 1032 434 998 425C1032 416 1048 400 1057 366Z" />
  </svg>
</template>

<style scoped>
.brand-mark { display: block; flex-shrink: 0; }
.ink { fill: var(--primary); stroke: var(--primary); stroke-width: 5; stroke-linejoin: round; }
.star { fill: var(--accent); }
/* 类名带 tone- 前缀：根节点会同时吃到父组件的 scoped 样式，不能和布局里的 .nav 这类名字撞上 */
.tone-nav .ink { fill: var(--logo-ink); stroke: var(--logo-ink); }
.tone-nav .star { fill: var(--logo-star); }
.tone-poster .ink { fill: var(--on-poster-a); stroke: var(--on-poster-a); }
.tone-poster .star { fill: var(--poster-ink); }
</style>
