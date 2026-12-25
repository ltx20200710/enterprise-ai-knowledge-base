<script setup lang="ts">
import { ref, useId, watch } from 'vue'
import { relevanceLabel } from '@/utils/format'
import type { Citation } from '@/types/api'

const props = defineProps<{ citation: Citation; index: number; highlighted?: boolean }>()

const expanded = ref(false)
const snippetId = useId()
watch(
  () => props.highlighted,
  (v) => {
    if (v) expanded.value = true
  },
)
</script>

<template>
  <div class="cite-card" :class="{ highlighted }">
    <button
      class="cite-head"
      type="button"
      :aria-expanded="expanded"
      :aria-controls="snippetId"
      @click="expanded = !expanded"
    >
      <span class="cite-idx">{{ index }}</span>
      <span class="cite-title">{{ citation.docTitle }}</span>
      <span v-if="citation.section" class="cite-section">{{ citation.section }}</span>
      <span class="cite-score">相关度 {{ relevanceLabel(citation.score) }}</span>
      <span class="cite-toggle">{{ expanded ? '收起原文' : '查看原文' }}</span>
    </button>
    <p v-if="expanded" :id="snippetId" class="cite-snippet">{{ citation.snippet }}</p>
  </div>
</template>

<style scoped>
.cite-card {
  border: 1px solid var(--line);
  border-radius: 10px;
  background: #fbfcfe;
  transition:
    border-color 0.2s,
    background 0.2s;
}
.cite-card.highlighted {
  border-color: var(--accent-bright);
  background: var(--accent-soft);
}
.cite-head {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 9px 12px;
  text-align: left;
  flex-wrap: wrap;
}
.cite-idx {
  flex: none;
  width: 19px;
  height: 19px;
  border-radius: 6px;
  background: var(--navy);
  color: #fff;
  font-size: 11.5px;
  font-weight: 650;
  display: grid;
  place-items: center;
}
.cite-title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--navy);
}
.cite-section {
  font-size: 12px;
  color: var(--muted);
  background: #eef2f7;
  padding: 1px 8px;
  border-radius: 99px;
}
.cite-score {
  font-size: 12px;
  color: var(--accent);
  margin-left: auto;
  white-space: nowrap;
}
.cite-toggle {
  font-size: 12px;
  color: var(--muted);
  white-space: nowrap;
}
.cite-snippet {
  padding: 0 12px 12px 39px;
  font-size: 13px;
  line-height: 1.7;
  color: #3c4a5a;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
