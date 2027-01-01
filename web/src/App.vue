<script setup>
import { computed } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore();
const router = useRouter();
const route = useRoute();

// 登录页与 404 不显示外壳 —— 一个还没登录的人看到「我的考试 / 题库管理」是没意义的，
// 404 则只需要一个安静的全屏页。
const showShell = computed(
  () => auth.isLoggedIn && route.name !== 'login' && route.name !== 'not-found'
);

const homeName = computed(() => (auth.role === 'teacher' ? 'teacher-exams' : 'student-exams'));

function logout() {
  auth.clear();
  router.push({ name: 'login' });
}
</script>

<template>
  <div class="app-shell" :class="showShell ? 'with-rail' : 'without-rail'">
    <template v-if="showShell">
      <!-- 桌面：左侧固定 rail。考试系统只有两三个入口，把导航放到左边比挤在顶栏
           更容易扫，也把顶部整条横向空间还给内容。 -->
      <aside class="app-rail">
        <div class="rail-top">
          <RouterLink :to="{ name: homeName }" class="brand">
            <!-- 品牌标记是一个旋转 45 度的方块，不用图标库：
                 为一个菱形装一个 300KB 的图标包不值得。 -->
            <span class="brand-mark" aria-hidden="true"></span>
            <span class="brand-text">
              <span class="brand-word">在线考试</span>
              <span class="brand-sub">在线考试系统</span>
            </span>
          </RouterLink>
          <span class="role-tag rail-role">{{ auth.role === 'teacher' ? '老师' : '学生' }}</span>
        </div>

        <nav class="nav" aria-label="主导航">
          <template v-if="auth.role === 'student'">
            <RouterLink :to="{ name: 'student-exams' }" class="nav-link">我的考试</RouterLink>
          </template>
          <template v-else-if="auth.role === 'teacher'">
            <RouterLink :to="{ name: 'teacher-exams' }" class="nav-link">考试管理</RouterLink>
            <RouterLink :to="{ name: 'teacher-questions' }" class="nav-link">题库管理</RouterLink>
          </template>
        </nav>

        <div class="rail-foot">
          <span class="user-name" :title="auth.realName">{{ auth.realName }}</span>
          <div class="rail-actions">
            <span class="role-tag">{{ auth.role === 'teacher' ? '老师' : '学生' }}</span>
            <button type="button" class="link-btn" @click="logout">退出</button>
          </div>
        </div>
      </aside>

      <!-- 窄屏：折叠成一条 sticky 顶栏，导航横向可滚动，不出现横向溢出。 -->
      <header class="app-topbar">
        <div class="topbar-inner">
          <RouterLink :to="{ name: homeName }" class="brand">
            <span class="brand-mark" aria-hidden="true"></span>
            <span class="brand-word">在线考试</span>
          </RouterLink>

          <nav class="nav" aria-label="主导航">
            <template v-if="auth.role === 'student'">
              <RouterLink :to="{ name: 'student-exams' }" class="nav-link">我的考试</RouterLink>
            </template>
            <template v-else-if="auth.role === 'teacher'">
              <RouterLink :to="{ name: 'teacher-exams' }" class="nav-link">考试管理</RouterLink>
              <RouterLink :to="{ name: 'teacher-questions' }" class="nav-link">题库管理</RouterLink>
            </template>
          </nav>

          <div class="user-area">
            <span class="user-name" :title="auth.realName">{{ auth.realName }}</span>
            <span class="role-tag">{{ auth.role === 'teacher' ? '老师' : '学生' }}</span>
            <button type="button" class="link-btn" @click="logout">退出</button>
          </div>
        </div>
      </header>
    </template>

    <main :class="showShell ? 'app-main' : 'app-main-full'">
      <RouterView />
    </main>
  </div>
</template>
