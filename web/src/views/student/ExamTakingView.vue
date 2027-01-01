<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from '@/utils/feedback'
import { startExam, saveAnswer, submitExam } from '@/api'
import { useAuthStore } from '@/stores/auth'
import {
  parseLocal,
  formatRemaining,
  choicesOf,
  typeLabel,
  joinMultiAnswer,
  splitMultiAnswer
} from '@/utils/exam'
import SkeletonBlock from '@/components/SkeletonBlock.vue'
import ErrorState from '@/components/ErrorState.vue'
import EmptyState from '@/components/EmptyState.vue'

const route = useRoute();
const router = useRouter();
const auth = useAuthStore();

const examId = Number(route.params.examId);
const loading = ref(true);
const loadError = ref('');
const recordId = ref(null);
const paper = ref([]);
const deadlineAt = ref(null);
const remaining = ref(0);
const submitting = ref(false);
const answers = ref({});
const savingIds = ref(new Set());
const submitted = ref(false);
// 标记（自己回头想再看一眼的题）。只活在本次答题里，不提交给后端 ——
// 它是个纯粹的「阅读姿势」，不是答案的一部分，后端也没有这个字段。
const marked = ref(new Set());
// 刚跳转到的题，短暂高亮一下，否则点了题号屏幕滚动后用户找不到落点
const flashId = ref(null);

let tickTimer = null;
let ws = null;
let flashTimer = null;
let serverOffsetMs = 0;
const saveChains = new Map();

const answeredCount = computed(
  () => paper.value.filter((q) => {
    const v = answers.value[q.id];
    return v !== undefined && v !== null && String(v).length > 0;
  }).length
);

const totalScore = computed(() => paper.value.reduce((s, q) => s + (q.score || 0), 0));

// 答题卡上的三个数字：已答 / 未答 / 标记。未答由总数减出来，不另存一份状态。
const unansweredCount = computed(() => Math.max(0, paper.value.length - answeredCount.value));
const markedCount = computed(() => marked.value.size);
// 当前读到第几题（从 0 开始）：答题卡用它区分「当前」与已答/未答。
const currentIdx = ref(0);

const remainText = computed(() => formatRemaining(remaining.value));

const urgent = computed(() => remaining.value > 0 && remaining.value <= 300);

const isAnswered = (q) => {
  const v = answers.value[q.id];
  return v !== undefined && v !== null && String(v).length > 0;
};

// 未答题号（从 1 开始，给人看的）。交卷前用它拼提示，
// 也用它算答题卡上的「还剩几题」。
const unansweredNumbers = computed(
  () => paper.value.map((q, i) => (isAnswered(q) ? 0 : i + 1)).filter(Boolean)
);

// 题号补两位：01 02 … 10。等宽数字配上补零，十道题的题号左边缘才对得齐。
function pad2(n) {
  return String(n).padStart(2, '0');
}

// 本地倒计时只是「显示」：每 30 秒从 deadlineAt 重算一次，而不是简单自减。
// 简单自减在页面被切到后台时会被浏览器节流，回来就慢了一大截；
// 用「截止时刻 - 当前时刻」重算，节流再厉害也不会漂。
function tick(allowAutoSubmit = true) {
  const d = parseLocal(deadlineAt.value);
  if (!d) return;
  remaining.value = Math.floor((d.getTime() - (Date.now() + serverOffsetMs)) / 1000);
  if (remaining.value <= 0 && allowAutoSubmit && !submitted.value && !submitting.value) {
    ElMessage.warning('考试时间已到，正在自动交卷');
    doSubmit(true);
  }
}

// WebSocket 只用来「校准」：服务端每 5 秒推一次权威剩余秒数。
// 连不上不影响答题 —— 本地倒计时照常走，只是没有服务端校准。
// 这就是为什么它是个增强而不是依赖：断线、代理不支持 upgrade 都能正常考。
function connectWs() {
  if (!auth.token) return;
  const proto = location.protocol === 'https:' ? 'wss:' : 'ws:';
  // 浏览器原生 WebSocket 不能带自定义请求头，token 只能走查询参数。
  const url =
    proto + '//' + location.host + '/ws/countdown?token=' +
    encodeURIComponent(auth.token) + '&examId=' + examId;
  try {
    ws = new WebSocket(url);
  } catch {
    return;
  }
  ws.onmessage = (ev) => {
    try {
      const msg = JSON.parse(ev.data);
      if (typeof msg.remainingSeconds === 'number') {
        remaining.value = msg.remainingSeconds;
      }
      if (msg.ended && !submitted.value && !submitting.value) {
        ElMessage.warning('考试已结束，正在自动交卷');
        doSubmit(true);
      }
    } catch {
      // 推送内容坏了就忽略，本地倒计时还在跑
    }
  };
  // 不重连：断了就用本地倒计时，重连逻辑对考试场景没有收益，反而可能重复触发
  ws.onerror = () => {};
}

async function load() {
  loading.value = true;
  loadError.value = '';
  try {
    const result = await startExam(examId);
    recordId.value = result.recordId;
    // 按 status 分流：已交卷的直接去成绩页。
    if (result.status !== 'ongoing') {
      router.replace({ name: 'exam-result', params: { recordId: result.recordId } });
      return;
    }
    paper.value = result.paper || [];
    deadlineAt.value = result.deadlineAt;
    const serverNow = parseLocal(result.serverTime);
    if (serverNow) serverOffsetMs = serverNow.getTime() - Date.now();
    // 每道题先按空白初始化，再用服务端带回来的已存作答覆盖。
    // 这一行不是可有可无的：没有它，刷新页面 / 换设备重进之后，
    // 界面会把已经存进 exam_answer 的答案全部显示成没答，
    // 答题卡「已答 0/10」、交卷弹窗「还有 N 道题没有作答」也都是假的。
    const saved = new Map();
    for (const a of result.answers || []) {
      if (a && a.questionId != null && a.userAnswer != null) {
        saved.set(a.questionId, a.userAnswer);
      }
    }
    for (const q of paper.value) {
      answers.value[q.id] = saved.has(q.id) ? saved.get(q.id) : '';
    }
    tick(false);
    tickTimer = setInterval(tick, 30000);
    connectWs();
  } catch (e) {
    // 这里不再弹完就跳走：拿不到卷子是「这一页没加载成功」，
    // 应该停在这一页并给一个重试按钮，而不是把人送回列表页、
    // 让他自己去猜刚才发生了什么。
    loadError.value = e.message;
  } finally {
    loading.value = false;
  }
}

// 每答一题立刻保存。为什么不做「交卷时一次性提交」：
// 断网、浏览器崩溃、误关标签页都会让整场作答消失，
// 而每题的答案本来就是一个独立的小请求，逐题保存的代价很低。
// 后端这个接口是 upsert，重复调用是覆盖，所以这里不需要防抖到「只发一次」。
function persist(q) {
  if (!recordId.value || submitted.value) return Promise.resolve();
  const value = answers.value[q.id] || '';
  const id = q.id;
  savingIds.value.add(id);
  const prev = saveChains.get(id) || Promise.resolve();
  const next = prev.catch(() => {}).then(async () => {
    try {
      await saveAnswer(recordId.value, id, value);
    } catch (e) {
      ElMessage.error('第 ' + q.seq + ' 题保存失败：' + e.message);
    } finally {
      if (saveChains.get(id) === next) {
        savingIds.value.delete(id);
        saveChains.delete(id);
      }
    }
  });
  saveChains.set(id, next);
  return next;
}

async function waitForPendingSaves() {
  while (saveChains.size > 0) {
    await Promise.allSettled(Array.from(saveChains.values()));
  }
}

function onMultiChange(q, vals) {
  // 排序后再拼：勾选顺序 D、A、C 和 A、C、D 是同一个答案集合，
  // 但会生成两个不同的字符串。排序让同一个选择永远只有一种表示。
  answers.value[q.id] = joinMultiAnswer(vals);
  persist(q);
}

function toggleMark(q) {
  if (marked.value.has(q.id)) {
    marked.value.delete(q.id);
  } else {
    marked.value.add(q.id);
  }
}

// 跳到第 idx 题（从 0 开始）。用 scrollIntoView 而不是自己算 offsetTop：
// 顶部有一个 sticky 的时间条，手算会把题头盖住一部分。
function jumpTo(idx) {
  const el = document.getElementById('q-' + idx);
  if (!el) return;
  currentIdx.value = idx;
  el.scrollIntoView({ behavior: 'smooth', block: 'start' });
  flashId.value = idx;
  if (flashTimer) clearTimeout(flashTimer);
  flashTimer = setTimeout(() => { flashId.value = null; }, 1200);
}

async function doSubmit(auto) {
  if (submitting.value || submitted.value) return;
  submitting.value = true;
  try {
    await waitForPendingSaves();
    const result = await submitExam(recordId.value);
    submitted.value = true;
    if (result.score !== null && result.score !== undefined) {
      ElMessage.success('交卷成功，得分 ' + result.score);
    } else {
      // score 为 null 是「已交卷，判分中」，不是失败
      ElMessage.success('交卷成功，正在判分');
    }
    router.replace({ name: 'exam-result', params: { recordId: recordId.value } });
  } catch (e) {
    if (auto) {
      // 自动交卷失败（比如已经超时被服务端自动交掉了）：还是去成绩页，
      // 让成绩页去解释当前状态，而不是把学生留在答题界面上
      router.replace({ name: 'exam-result', params: { recordId: recordId.value } });
    } else {
      ElMessage.error(e.message);
    }
  } finally {
    submitting.value = false;
  }
}

// 交卷确认。旧版只有一句「还有 N 道题没有作答」，学生看到 N 之后
// 只能自己一题一题翻回去找 —— 而这时卷子可能有两三千像素高。
// 现在把未答题号直接列出来，并且在弹窗里点得动（点了就跳过去）。
async function onSubmitClick() {
  const missing = unansweredNumbers.value;
  const boxes = missing.map((n) => '<b class="mb-no">' + n + '</b>').join('');
  const tip = missing.length
    ? '<p>还有 <b>' + missing.length + '</b> 道题没有作答：</p><p class="mb-list">' + boxes + '</p><p>交卷后不能修改。确定交卷吗？</p>'
    : '<p>全部题目都已作答。</p><p>交卷后不能修改，确定交卷吗？</p>';
  try {
    await ElMessageBox.confirm(tip, '确认交卷', {
      // 这段 HTML 里只有题目序号（数字），没有任何用户输入，所以拼接是安全的。
      dangerouslyUseHTMLString: true,
      confirmButtonText: missing.length ? '仍然交卷' : '交卷',
      cancelButtonText: '再检查一下',
      type: missing.length ? 'warning' : 'info',
      customClass: 'submit-confirm'
    });
  } catch {
    return;
  }
  doSubmit(false);
}

// 滚动时同步「当前题」：哪道题的顶部越过了时间条下沿，当前就是它。
// 用 getBoundingClientRect 而不是 IntersectionObserver：只需要这一个判断，
// 计算便宜，而且在 jsdom / 老浏览器里也不会因为缺少构造器而抛错。
function syncCurrent() {
  const cards = document.querySelectorAll('.q-card');
  if (!cards.length) return;
  const bar = document.querySelector('.bar');
  const top = (bar ? bar.getBoundingClientRect().bottom : 0) + 24;
  let idx = 0;
  cards.forEach((el, i) => {
    if (el.getBoundingClientRect().top <= top) idx = i;
  });
  if (window.scrollY > 0 && window.innerHeight + window.scrollY >= document.documentElement.scrollHeight - 2) {
    idx = cards.length - 1;
  }
  currentIdx.value = idx;
}

onMounted(() => {
  load();
  window.addEventListener('scroll', syncCurrent, { passive: true });
});

onBeforeUnmount(() => {
  window.removeEventListener('scroll', syncCurrent);
  if (tickTimer) clearInterval(tickTimer);
  if (flashTimer) clearTimeout(flashTimer);
  if (ws) {
    ws.onclose = null;
    ws.close();
  }
});
</script>

<template>
  <div v-loading="loading" class="taking">
    <!-- 顶部固定条：剩余时间 + 进度 + 交卷。考试页最需要随时可见的就是这三样。
         时间用超大字号，是这一屏里唯一会变的东西 —— 它值得占掉最显眼的位置。 -->
    <div v-if="!loadError" class="bar">
      <div class="bar-left">
        <p class="eyebrow">Time Remaining</p>
        <span class="clock display-num" :class="{ urgent }">{{ remainText }}</span>
      </div>
      <div class="bar-mid">
        <span class="bar-label">已答</span>
        <strong>{{ answeredCount }}</strong>
        <span class="muted">/ {{ paper.length }}</span>
      </div>
      <el-button type="primary" round :loading="submitting" @click="onSubmitClick">交卷</el-button>
    </div>

    <SkeletonBlock v-if="loading" :rows="8" />

    <ErrorState
      v-else-if="loadError"
      title="这张卷子没能打开"
      :message="loadError"
      @retry="load"
    />

    <template v-else>
      <div class="taking-body">
        <div class="paper">
          <section
            v-for="(q, idx) in paper"
            :id="'q-' + idx"
            :key="q.id"
            class="q-card"
            :class="{ 'q-card-flash': flashId === idx, 'q-card-marked': marked.has(q.id) }"
          >
            <div class="q-grid">
              <!-- 左侧：超大题号 + 分值。参考图里题号是整屏最重的元素，
                   它承担「我现在在第几题」这个信息，比一个圆点小徽标有效得多。 -->
              <div class="q-index">
                <span class="q-no display-num">{{ pad2(idx + 1) }}</span>
                <span class="q-score">{{ q.score }} 分</span>
              </div>

              <div class="q-main">
                <div class="q-meta">
                  <span class="q-type">{{ typeLabel(q.type) }}</span>
                  <span v-if="savingIds.has(q.id)" class="q-saving">保存中…</span>
                  <button
                    type="button"
                    class="q-mark"
                    :class="{ on: marked.has(q.id) }"
                    :aria-pressed="marked.has(q.id)"
                    @click="toggleMark(q)"
                  >
                    {{ marked.has(q.id) ? '已标记' : '标记' }}
                  </button>
                </div>

                <p class="q-stem">{{ q.stem }}</p>

                <!-- 单选 / 判断：一个选项即提交 -->
                <el-radio-group
                  v-if="q.type === 'single' || q.type === 'judge'"
                  v-model="answers[q.id]"
                  class="q-options"
                  @change="persist(q)"
                >
                  <el-radio
                    v-for="(opt, i) in choicesOf(q)"
                    :key="opt.key"
                    :value="opt.key"
                    class="q-option"
                  >
                    <span class="opt-idx">{{ pad2(i + 1) }}</span>
                    <span class="opt-text">{{ opt.text }}</span>
                  </el-radio>
                </el-radio-group>

                <!-- 多选：勾完一次提交。el-checkbox-group 的 v-model 是数组，
                     提交前要转成 'ABC' 这种字符串，后端 GradingRule 按字符集合比较 -->
                <el-checkbox-group
                  v-else-if="q.type === 'multiple'"
                  :model-value="splitMultiAnswer(answers[q.id])"
                  class="q-options"
                  @change="(vals) => onMultiChange(q, vals)"
                >
                  <el-checkbox
                    v-for="(opt, i) in choicesOf(q)"
                    :key="opt.key"
                    :value="opt.key"
                    class="q-option"
                  >
                    <span class="opt-idx">{{ pad2(i + 1) }}</span>
                    <span class="opt-text">{{ opt.text }}</span>
                  </el-checkbox>
                </el-checkbox-group>
              </div>
            </div>
          </section>

          <EmptyState
            v-if="!paper.length"
            text="这张卷子还没有题目，请联系老师。"
          />

          <div v-if="paper.length" class="submit-row">
            <span class="muted">本卷共 {{ paper.length }} 题，总分 {{ totalScore }} 分</span>
            <el-button type="primary" round size="large" :loading="submitting" @click="onSubmitClick">
              交卷
            </el-button>
          </div>
        </div>

        <!-- 答题卡：题号宫格 + 已答/未答/标记三色 + 点击跳转。
             旧版一张卷子要滚近 3000 像素，顶部只有一个「已答 3/10」，
             想回第 2 题改一个答案只能靠手滚。 -->
        <aside v-if="paper.length" class="answer-card" aria-label="答题卡">
          <div class="ac-head">
            <p class="eyebrow">Answer Sheet</p>
            <div class="ac-progress">
              <span class="ac-done display-num">{{ answeredCount }}</span>
              <span class="ac-total">/ {{ paper.length }}</span>
            </div>
          </div>
          <div class="ac-grid">
            <button
              v-for="(q, idx) in paper"
              :key="q.id"
              type="button"
              class="ac-cell"
              :class="{
                'is-done': isAnswered(q),
                'is-marked': marked.has(q.id),
                'is-current': currentIdx === idx
              }"
              :aria-current="currentIdx === idx ? 'true' : undefined"
              :title="'第 ' + (idx + 1) + ' 题' + (isAnswered(q) ? '（已答）' : '（未答）') + (marked.has(q.id) ? ' · 已标记' : '')"
              @click="jumpTo(idx)"
            >
              {{ idx + 1 }}
            </button>
          </div>
          <div class="ac-legend">
            <span><i class="dot dot-done" />已答 <strong>{{ answeredCount }}</strong></span>
            <span><i class="dot dot-todo" />未答 <strong>{{ unansweredCount }}</strong></span>
            <span><i class="dot dot-mark" />标记 <strong>{{ markedCount }}</strong></span>
          </div>
        </aside>
      </div>
    </template>
  </div>
</template>

<style scoped>
.taking {
  /* 阅读宽度上限：再宽，长题干一行就超过 60 字的舒适区。 */
  max-width: 1040px;
  margin: 0 auto;
  padding-bottom: 40px;
}

/* ---------------- 顶部时间条 ----------------
   时间条在页面里 sticky：滚到第 8 题时倒计时和交卷仍在视野内。
   top 用 --top-offset：桌面没有顶栏时是 12px；<1024px 时让开 sticky 顶栏。 */
.bar {
  position: sticky;
  top: var(--top-offset, 12px);
  z-index: 6;
  display: flex;
  align-items: center;
  gap: 32px;
  padding: 14px 24px;
  margin-bottom: 10px;
  background: rgba(255, 253, 251, 0.93);
  backdrop-filter: saturate(160%) blur(10px);
  -webkit-backdrop-filter: saturate(160%) blur(10px);
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
}

.bar-left {
  flex: none;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.clock {
  font-size: 38px;
  color: var(--ink);
}

/* 最后 5 分钟变珊瑚色，是唯一一个「不说也想让人看到」的状态 */
.clock.urgent {
  color: var(--accent-strong);
}

.bar-mid {
  flex: 1;
  min-width: 0;
  display: flex;
  align-items: baseline;
  gap: 6px;
  font-size: 14px;
}

.bar-mid strong {
  font-size: 22px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.bar-label {
  color: var(--ink-4);
  font-size: 11px;
  letter-spacing: 0.12em;
  text-transform: uppercase;
}

.muted {
  color: var(--ink-4);
  font-size: 13px;
}

/* 左边卷子、右边答题卡。答题卡是 sticky 的：滚到第 8 题时它还在视野里 */
.taking-body {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 212px;
  gap: 32px;
  align-items: start;
}

.taking-body > * {
  min-width: 0;
}

.paper {
  min-width: 0;
}

/* ---------------- 单题 ----------------
   不用一张张卡片堆叠：题与题之间只有一条细线。
   去掉卡片的边框和圆角，版面立刻安静下来，题号才有分量。 */
.q-card {
  padding: 40px 4px 44px;
  border-bottom: 1px solid var(--line);
  scroll-margin-top: calc(var(--top-offset, 12px) + 112px);
  transition: background 0.25s;
  background: transparent;
}

/* 跳转高亮用底色而不是 outline：outline 会贴着内容边缘画，
   在去掉卡片边框之后会显得像选中框，底色更像「翻到这一页」。 */
.q-card-flash {
  background: var(--accent-soft);
}

.q-card-marked .q-no {
  color: var(--accent-ink);
}

.q-grid {
  display: grid;
  grid-template-columns: 84px minmax(0, 1fr);
  gap: 24px;
}

.q-index {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 2px;
}

.q-no {
  font-size: 46px;
  color: var(--ink-4);
}

.q-score {
  font-size: 11px;
  letter-spacing: 0.1em;
  color: var(--ink-4);
}

.q-main {
  min-width: 0;
}

.q-meta {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.q-type {
  font-size: 11px;
  letter-spacing: 0.14em;
  text-transform: uppercase;
  color: var(--ink-4);
}

.q-saving {
  font-size: 11px;
  color: var(--accent-ink);
}

.q-mark {
  margin-left: auto;
  padding: 4px 0;
  border: 0;
  border-bottom: 1px solid transparent;
  background: none;
  color: var(--ink-4);
  font: inherit;
  font-size: 12px;
  cursor: pointer;
}

.q-mark:hover {
  color: var(--accent-ink);
  border-bottom-color: var(--accent);
}

.q-mark.on {
  color: var(--accent-ink);
  border-bottom-color: var(--accent);
  font-weight: 500;
}

.q-stem {
  margin: 0 0 22px;
  font-size: 19px;
  font-weight: 500;
  letter-spacing: -0.015em;
  line-height: 1.55;
  /* 题干最长一行别超过 60 字，再宽眼睛要来回扫 */
  max-width: 60ch;
  /* 长串英文 / 代码不换行时也绝不能把页面撑出横向滚动 */
  overflow-wrap: anywhere;
}

/* ---------------- 选项 ----------------
   每个选项是「两位序号 + 内容」的一整行，选中时整行填色。
   这里把 Element Plus 的圆点藏掉（用视觉隐藏而不是 display:none，
   否则键盘就没法聚焦了），让整行自己承担选中态。 */
.q-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
  width: 100%;
}

:deep(.el-radio),
:deep(.el-checkbox) {
  display: flex;
  align-items: center;
  width: 100%;
  height: auto;
  margin: 0;
  padding: 13px 18px;
  border: 1px solid var(--line);
  border-radius: var(--r-md);
  background: var(--surface);
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

:deep(.el-radio:hover),
:deep(.el-checkbox:hover) {
  border-color: var(--ink-4);
}

/* 视觉隐藏原始 input，保留键盘可达与读屏可读 */
:deep(.el-radio__input),
:deep(.el-checkbox__input) {
  position: absolute;
  width: 1px;
  height: 1px;
  margin: 0;
  overflow: hidden;
  clip: rect(0 0 0 0);
  white-space: nowrap;
}

/* 焦点环要自己画：原始 input 被隐藏后，浏览器默认的 focus 描边也看不见了 */
:deep(.el-radio:focus-within),
:deep(.el-checkbox:focus-within) {
  outline: 2px solid var(--accent);
  outline-offset: 2px;
}

:deep(.el-radio__label),
:deep(.el-checkbox__label) {
  display: flex;
  align-items: baseline;
  gap: 14px;
  min-width: 0;
  padding: 0;
  font-size: 15px;
  line-height: 1.5;
  color: var(--ink-2);
  white-space: normal;
  overflow-wrap: anywhere;
}

.opt-idx {
  flex: none;
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  color: var(--ink-4);
}

.opt-text {
  min-width: 0;
}

/* 选中：整行珊瑚色实心 + 白字。这是这一屏里最醒目的一处，
   也是唯一用强调色的地方 —— 颜色越少，「选中的是它」越明确。 */
:deep(.el-radio.is-checked),
:deep(.el-checkbox.is-checked) {
  background: var(--accent);
  border-color: var(--accent);
}

:deep(.el-radio.is-checked .el-radio__label),
:deep(.el-checkbox.is-checked .el-checkbox__label),
:deep(.el-radio.is-checked .opt-idx),
:deep(.el-checkbox.is-checked .opt-idx) {
  color: #fff;
}

.submit-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 28px 4px 0;
}

/* ---------------- 答题卡 ---------------- */
.answer-card {
  position: sticky;
  /* 让开顶部时间条：top-offset + 时间条高度 + 一点呼吸 */
  top: calc(var(--top-offset, 12px) + 112px);
  min-width: 0;
  max-height: calc(100vh - var(--top-offset, 12px) - 132px);
  overflow-y: auto;
  padding: 20px 18px;
  background: var(--surface);
  border: 1px solid var(--line);
  border-radius: var(--r-lg);
  scrollbar-width: thin;
}

.ac-head {
  min-width: 0;
}

.ac-progress {
  margin: 8px 0 14px;
  display: flex;
  align-items: baseline;
  gap: 4px;
}

.ac-done {
  font-size: 30px;
  color: var(--ink);
}

.ac-total {
  font-size: 13px;
  color: var(--ink-4);
}

.ac-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(28px, 1fr));
  gap: 6px;
}

.ac-cell {
  aspect-ratio: 1;
  padding: 0;
  border: 1px solid var(--line);
  border-radius: var(--r-xs);
  background: transparent;
  color: var(--ink-3);
  font: inherit;
  font-size: 13px;
  font-variant-numeric: tabular-nums;
  cursor: pointer;
  transition: border-color 0.15s, background 0.15s, color 0.15s;
}

.ac-cell:hover {
  border-color: var(--ink);
  color: var(--ink);
}

/* 已答：填充；未答：空白轮廓。两者靠「有没有底」区分，
   不靠颜色深浅 —— 色弱的人也能分出来。 */
.ac-cell.is-done {
  background: var(--accent);
  border-color: var(--accent);
  color: #fff;
}

/* 标记：底下加一条横线，和已答的填充不冲突（已答+标记能同时成立） */
.ac-cell.is-marked {
  box-shadow: inset 0 -3px 0 var(--ink);
}

/* 当前读到的那一题：外圈描边，和已答 / 标记叠加时依然看得出来 */
.ac-cell.is-current {
  outline: 2px solid var(--ink);
  outline-offset: 1px;
}

.ac-legend {
  display: flex;
  flex-wrap: wrap;
  gap: 8px 10px;
  margin-top: 16px;
  font-size: 11px;
  color: var(--ink-4);
}

.ac-legend span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  white-space: nowrap;
}

.ac-legend strong {
  color: var(--ink-2);
  font-weight: 500;
  font-variant-numeric: tabular-nums;
}

.dot {
  display: inline-block;
  width: 9px;
  height: 9px;
  border-radius: 2px;
  border: 1px solid var(--line);
}

.dot-done { background: var(--accent); border-color: var(--accent); }
.dot-todo { background: transparent; }
.dot-mark { background: transparent; box-shadow: inset 0 -3px 0 var(--ink); }

/* ---------------- 中等宽度（桌面但有侧栏）：两栏保留，把间距收紧 ---------------- */
@media (max-width: 1180px) {
  .taking-body {
    grid-template-columns: minmax(0, 1fr) 196px;
    gap: 24px;
  }

  .q-grid {
    grid-template-columns: 64px minmax(0, 1fr);
    gap: 16px;
  }

  .q-no {
    font-size: 38px;
  }

  .q-card {
    padding: 34px 2px 38px;
  }
}

/* ---------------- 窄屏：答题卡变成题目上方的横向滚动条 ----------------
   不隐藏它 —— 手机用户比桌面用户更需要「跳到第几题」。
   横排 + overflow-x 让 N 道题只占一行高度，不把第一题顶到屏幕外。 */
@media (max-width: 900px) {
  .taking {
    padding-bottom: 28px;
  }

  .taking-body {
    grid-template-columns: minmax(0, 1fr);
    gap: 18px;
  }

  .answer-card {
    position: static;
    order: -1;
    max-height: none;
    overflow: visible;
    display: grid;
    grid-template-columns: minmax(0, 1fr);
    gap: 10px;
    padding: 12px 14px;
    border-radius: var(--r-md);
  }

  .ac-head {
    display: flex;
    align-items: baseline;
    justify-content: space-between;
    gap: 12px;
  }

  .ac-head .eyebrow {
    flex: none;
  }

  .ac-progress {
    margin: 0;
    gap: 3px;
  }

  .ac-done {
    font-size: 24px;
  }

  .ac-grid {
    display: flex;
    gap: 6px;
    overflow-x: auto;
    padding: 2px 1px 4px;
    scrollbar-width: thin;
    -webkit-overflow-scrolling: touch;
  }

  .ac-cell {
    flex: 0 0 34px;
    width: 34px;
    height: 34px;
    aspect-ratio: auto;
  }

  .ac-legend {
    margin-top: 0;
    gap: 6px 12px;
  }

  .bar {
    gap: 16px;
    padding: 12px 16px;
    flex-wrap: wrap;
  }

  .clock {
    font-size: 30px;
  }

  .q-grid {
    grid-template-columns: minmax(0, 1fr);
    gap: 10px;
  }

  .q-no {
    font-size: 34px;
  }

  .q-index {
    flex-direction: row;
    align-items: baseline;
    gap: 10px;
    padding-top: 0;
  }

  .q-card {
    padding: 28px 0 32px;
  }

  .q-stem {
    font-size: 17px;
  }
}

@media (max-width: 640px) {
  .bar {
    gap: 10px 14px;
    padding: 10px 14px;
  }

  .clock {
    font-size: 26px;
  }

  .bar-mid strong {
    font-size: 19px;
  }

  .q-card {
    padding: 24px 0 28px;
  }

  .q-meta {
    flex-wrap: wrap;
    gap: 10px;
  }

  .submit-row {
    padding-top: 22px;
    flex-direction: column;
    align-items: stretch;
    gap: 10px;
  }

  .submit-row .el-button {
    width: 100%;
  }
}

@media (max-width: 380px) {
  .bar {
    gap: 8px 10px;
  }

  .clock {
    font-size: 24px;
  }

  .bar-mid {
    font-size: 12px;
  }
}
</style>
