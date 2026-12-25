<script setup lang="ts">
import { computed, defineComponent, h, type PropType } from 'vue'
import { parseAnswer, type AnswerSegment } from '@/utils/answer'

const props = defineProps<{ content: string }>()
const emit = defineEmits<{ cite: [index: number] }>()

const blocks = computed(() => parseAnswer(props.content))

/** 行内段渲染（段落/列表/表格共用）：引用为真 button，键盘可达；链接已在解析层过滤。 */
const Segments = defineComponent({
  props: { segments: { type: Array as PropType<AnswerSegment[]>, required: true } },
  setup(segProps) {
    return () =>
      segProps.segments.map((seg, si) => {
        switch (seg.kind) {
          case 'strong':
            return h('strong', { key: si }, seg.text)
          case 'code':
            return h('code', { key: si, class: 'inline-code' }, seg.text)
          case 'link': {
            const external = /^https?:\/\//i.test(seg.href)
            return h(
              'a',
              {
                key: si,
                href: seg.href,
                ...(external ? { target: '_blank', rel: 'noopener noreferrer' } : {}),
              },
              seg.text,
            )
          }
          case 'citation':
            return h(
              'button',
              {
                key: si,
                type: 'button',
                class: 'cite-mark',
                title: '查看引用来源',
                'aria-label': `查看引用来源 ${seg.index}`,
                onClick: () => emit('cite', seg.index),
              },
              `[${seg.index}]`,
            )
          default:
            return h('span', { key: si }, seg.text)
        }
      })
  },
})
</script>

<template>
  <div class="answer-text">
    <template v-for="(block, bi) in blocks" :key="bi">
      <p v-if="block.kind === 'paragraph'">
        <Segments :segments="block.segments" />
      </p>
      <p v-else-if="block.kind === 'list-item'" class="list-item">
        <span v-if="block.ordered" class="list-index">{{ block.index }}.</span>
        <span v-else class="bullet" aria-hidden="true"></span>
        <span><Segments :segments="block.segments" /></span>
      </p>
      <div v-else-if="block.kind === 'table'" class="table-wrap">
        <table class="answer-table">
          <thead>
            <tr>
              <th v-for="(cell, ci) in block.headers" :key="ci">
                <Segments :segments="cell" />
              </th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="(row, ri) in block.rows" :key="ri">
              <td v-for="(cell, ci) in row" :key="ci">
                <Segments :segments="cell" />
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <pre v-else class="code-block"><code>{{ block.text }}</code></pre>
    </template>
  </div>
</template>

<style scoped>
.answer-text p {
  margin: 0 0 8px;
  font-size: 14.5px;
  line-height: 1.75;
  word-break: break-word;
}
.answer-text p:last-child {
  margin-bottom: 0;
}
.list-item {
  display: flex;
  gap: 9px;
  padding-left: 4px;
}
.bullet {
  flex: none;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--accent);
  margin-top: 10px;
}
.list-index {
  flex: none;
  min-width: 20px;
  font-weight: 650;
  color: var(--accent);
}
.cite-mark {
  color: var(--accent);
  font-size: 11px;
  font-weight: 650;
  cursor: pointer;
  padding: 0 1px;
  vertical-align: super;
  line-height: 1;
}
.cite-mark:hover {
  text-decoration: underline;
}
.inline-code {
  background: #eef2f7;
  border-radius: 5px;
  padding: 1px 5px;
  font-size: 13px;
  word-break: break-all;
}
.table-wrap {
  overflow-x: auto;
  margin: 0 0 10px;
}
.answer-table {
  border-collapse: collapse;
  font-size: 13.5px;
  line-height: 1.6;
  min-width: 60%;
}
.answer-table th,
.answer-table td {
  border: 1px solid var(--line);
  padding: 7px 11px;
  text-align: left;
  vertical-align: top;
}
.answer-table th {
  background: #eef2f7;
  font-weight: 650;
  color: var(--navy);
  white-space: nowrap;
}
.code-block {
  background: #0b1e36;
  color: #d7e6f5;
  border-radius: 10px;
  padding: 13px 15px;
  font-size: 12.5px;
  line-height: 1.65;
  overflow-x: auto;
  white-space: pre;
  margin: 0 0 10px;
}
</style>
