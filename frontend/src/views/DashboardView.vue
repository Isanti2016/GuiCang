<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from "vue";
import { fetchDashboardSummary, type DashboardSummary } from "@/api/dashboard";
import {
  fetchOverview,
  fetchSeries,
  type HostMetrics,
  type SeriesPoint,
} from "@/api/monitor";
import { useECharts } from "@/composables/useECharts";

const summary = ref<DashboardSummary | null>(null);
const overview = ref<HostMetrics | null>(null);
const cpuPoints = ref<SeriesPoint[]>([]);
const memPoints = ref<SeriesPoint[]>([]);

const trendRef = ref<HTMLElement | null>(null);
const fileTypeRef = ref<HTMLElement | null>(null);
const userStorageRef = ref<HTMLElement | null>(null);
const { setOption: setTrendOption, clear: clearTrend } = useECharts(trendRef);
const { setOption: setFileTypeOption, clear: clearFileType } =
  useECharts(fileTypeRef);
const { setOption: setUserStorageOption, clear: clearUserStorage } =
  useECharts(userStorageRef);

/* ---------- 格式化 ---------- */

/** KB 转人类可读大小。 */
const formatBytes = (kb: number): string => {
  if (kb <= 0) return "0 B";
  const units = ["KB", "MB", "GB", "TB"];
  let value = kb;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit += 1;
  }
  return `${value.toFixed(1)} ${units[unit]}`;
};

const pct = (value: number): string => `${value.toFixed(1)}%`;
const clock = (ts: number): string =>
  new Date(ts).toLocaleTimeString("zh-CN", {
    hour12: false,
    hour: "2-digit",
    minute: "2-digit",
  });

/* ---------- KPI ---------- */

const diskUsedKb = computed(() => {
  const s = summary.value;
  if (!s) return 0;
  return Math.max(0, s.diskTotalKb - s.diskAvailKb);
});
const diskUsedPercent = computed(() => summary.value?.diskUsedPercent ?? 0);
/** 真实文件数 = 索引条目数 - 目录数，KPI 展示用。 */
const fileOnlyTotal = computed(() => {
  const s = summary.value;
  return s ? Math.max(0, s.fileTotal - s.fileDirs) : 0;
});
const cpuPercent = computed(() => overview.value?.cpu ?? 0);
const memPercent = computed(() => {
  const m = overview.value;
  if (!m || m.memTotalKb <= 0) return 0;
  return ((m.memTotalKb - m.memAvailKb) * 100) / m.memTotalKb;
});
const loadAvg = computed(() => {
  const o = overview.value;
  return o ? `${o.load1.toFixed(2)} / ${o.load5.toFixed(2)} / ${o.load15.toFixed(2)}` : "—";
});
const memDetail = computed(() => {
  const o = overview.value;
  if (!o || o.memTotalKb <= 0) return "—";
  return `${formatBytes(o.memTotalKb - o.memAvailKb)} / ${formatBytes(o.memTotalKb)}`;
});
/** 运行时长（天/小时），来自 uptimeSec。 */
const uptimeText = computed(() => {
  const sec = overview.value?.uptimeSec ?? 0;
  if (sec <= 0) return "—";
  const day = Math.floor(sec / 86400);
  const hour = Math.floor((sec % 86400) / 3600);
  return day > 0 ? `${day} 天 ${hour} 小时` : `${hour} 小时`;
});
/** 进度条颜色：超过阈值转为警示色。 */
const barColor = (value: number): string => {
  if (value >= 90) return "linear-gradient(90deg,#ff8a80,#ff5252)";
  if (value >= 75) return "linear-gradient(90deg,#ffd666,#ffb020)";
  return "linear-gradient(90deg,#6ec8ff,#3d8bff)";
};

/* ---------- 趋势图：CPU + 内存双线 ---------- */

const trendRange = computed(() => {
  const pts = cpuPoints.value;
  if (pts.length < 2) return "采样中…";
  return `${clock(pts[0].timestamp)} — ${clock(pts[pts.length - 1].timestamp)}`;
});

const cpuPeak = computed(() => {
  const pts = cpuPoints.value;
  if (pts.length === 0) return 0;
  return Math.max(...pts.map((p) => p.value));
});

function renderTrend(): void {
  const cpu = cpuPoints.value;
  const mem = memPoints.value;
  if (cpu.length === 0) {
    clearTrend();
    setTrendOption({
      title: {
        text: "暂无采样数据",
        left: "center",
        top: "45%",
        textStyle: { color: "#8fb6dd", fontSize: 13, fontWeight: 400 },
      },
    });
    return;
  }
  const labels = cpu.map((p) => clock(p.timestamp));
  // 内存序列与 CPU 时间点可能不完全对齐，按时间戳建索引后再对齐
  const memMap = new Map(mem.map((p) => [p.timestamp, p.value]));
  setTrendOption({
    tooltip: {
      trigger: "axis",
      backgroundColor: "rgba(6,20,42,0.92)",
      borderColor: "rgba(126,210,255,0.3)",
      textStyle: { color: "#cfe7f8", fontSize: 12 },
      valueFormatter: (v: unknown) => `${Number(v).toFixed(1)}%`,
    },
    legend: {
      right: 14,
      top: 2,
      itemWidth: 10,
      itemHeight: 10,
      textStyle: { color: "#9fc6ea", fontSize: 11 },
    },
    grid: { left: 44, right: 18, top: 34, bottom: 26 },
    xAxis: {
      type: "category",
      boundaryGap: false,
      data: labels,
      axisLabel: { color: "#7fa8cc", fontSize: 10, hideOverlap: true },
      axisLine: { lineStyle: { color: "rgba(126,210,255,0.25)" } },
      axisTick: { show: false },
    },
    yAxis: {
      type: "value",
      // 低负载时保持 5% 上限，避免曲线被放大成锯齿
      max: (extent: { max: number }) => (extent.max <= 5 ? 5 : Math.ceil(extent.max * 1.15)),
      axisLabel: { color: "#7fa8cc", fontSize: 10, formatter: "{value}%" },
      splitLine: { lineStyle: { color: "rgba(126,210,255,0.10)" } },
    },
    series: [
      {
        name: "CPU",
        type: "line",
        smooth: true,
        showSymbol: false,
        data: cpu.map((p) => Number(p.value.toFixed(1))),
        lineStyle: { width: 2, color: "#4dabff" },
        itemStyle: { color: "#4dabff" },
        areaStyle: {
          color: {
            type: "linear", x: 0, y: 0, x2: 0, y2: 1,
            colorStops: [
              { offset: 0, color: "rgba(77,171,255,0.28)" },
              { offset: 1, color: "rgba(77,171,255,0.01)" },
            ],
          },
        },
      },
      {
        name: "内存",
        type: "line",
        smooth: true,
        showSymbol: false,
        data: cpu.map((p) => {
          const v = memMap.get(p.timestamp);
          return v === undefined ? null : Number(v.toFixed(1));
        }),
        lineStyle: { width: 2, color: "#d4af37" },
        itemStyle: { color: "#d4af37" },
        connectNulls: true,
      },
    ],
  });
}

/* ---------- 文件类型构成 ---------- */

const fileTypes = computed(() => {
  const s = summary.value;
  if (!s) return [];
  const other = Math.max(
    0,
    s.fileTotal - s.fileDirs - s.fileImages - s.fileVideos - s.fileNotes,
  );
  return [
    { name: "图片", value: s.fileImages },
    { name: "视频", value: s.fileVideos },
    { name: "文档", value: s.fileNotes },
    { name: "其他", value: other },
  ].filter((d) => d.value > 0);
});

function renderFileType(): void {
  const data = fileTypes.value;
  if (data.length === 0) {
    clearFileType();
    return;
  }
  setFileTypeOption({
    tooltip: {
      trigger: "item",
      backgroundColor: "rgba(6,20,42,0.92)",
      borderColor: "rgba(126,210,255,0.3)",
      textStyle: { color: "#cfe7f8", fontSize: 12 },
      formatter: "{b}: {c} 个 ({d}%)",
    },
    // 只留图例，关闭扇区文字标签，避免同一信息在图上出现两次
    legend: {
      orient: "vertical",
      right: 8,
      top: "center",
      itemWidth: 10,
      itemHeight: 10,
      itemGap: 10,
      textStyle: { color: "#9fc6ea", fontSize: 12 },
      formatter: (name: string) => {
        const item = data.find((d) => d.name === name);
        return item ? `${name}  ${item.value}` : name;
      },
    },
    series: [
      {
        type: "pie",
        radius: ["52%", "78%"],
        center: ["38%", "50%"],
        avoidLabelOverlap: true,
        label: { show: false },
        labelLine: { show: false },
        itemStyle: {
          borderColor: "rgba(6,18,40,0.9)",
          borderWidth: 2,
        },
        emphasis: { scaleSize: 6 },
        data,
        color: ["#4dabff", "#d4af37", "#67e0a3", "#8b9dc3"],
      },
    ],
  });
}

/* ---------- 用户存储排行（横向条） ---------- */

const userStorageSorted = computed(() =>
  [...(summary.value?.userStorage ?? [])].sort((a, b) => b.bytes - a.bytes),
);

function renderUserStorage(): void {
  const list = userStorageSorted.value;
  if (list.length === 0) {
    clearUserStorage();
    setUserStorageOption({
      graphic: [
        {
          type: "text",
          left: "center",
          top: "middle",
          style: { text: "暂无个人空间数据", fill: "#6f8fb0", fontSize: 12 },
        },
      ],
    });
    return;
  }
  const rows = list.slice(0, 6);
  setUserStorageOption({
    tooltip: {
      trigger: "axis",
      axisPointer: { type: "shadow" },
      backgroundColor: "rgba(6,20,42,0.92)",
      borderColor: "rgba(126,210,255,0.3)",
      textStyle: { color: "#cfe7f8", fontSize: 12 },
      formatter: (params: unknown) => {
        const arr = Array.isArray(params) ? params : [params];
        const p = arr[0] as { dataIndex?: number };
        const row = rows[p.dataIndex ?? 0];
        if (!row) return "";
        return `${row.username}<br/>占用 ${formatBytes(row.bytes / 1024)} · ${row.fileCount} 个文件`;
      },
    },
    grid: { left: 68, right: 74, top: 8, bottom: 8, containLabel: false },
    xAxis: {
      type: "value",
      axisLabel: { show: false },
      axisLine: { show: false },
      axisTick: { show: false },
      splitLine: { show: false },
    },
    yAxis: {
      type: "category",
      inverse: true,
      data: rows.map((u) => u.username),
      axisLabel: {
        color: "#9fc6ea",
        fontSize: 12,
        width: 60,
        overflow: "truncate",
      },
      axisLine: { show: false },
      axisTick: { show: false },
    },
    series: [
      {
        type: "bar",
        barWidth: 12,
        showBackground: true,
        backgroundStyle: {
          color: "rgba(126,210,255,0.08)",
          borderRadius: 6,
        },
        data: rows.map((u) => u.bytes / 1024),
        itemStyle: {
          borderRadius: 6,
          color: {
            type: "linear", x: 0, y: 0, x2: 1, y2: 0,
            colorStops: [
              { offset: 0, color: "#3d8bff" },
              { offset: 1, color: "#6ec8ff" },
            ],
          },
        },
        label: {
          show: true,
          position: "right",
          color: "#bfe9ff",
          fontSize: 11,
          formatter: (p: unknown): string =>
            formatBytes((p as { value?: number }).value ?? 0),
        },
      },
    ],
  });
}

/* ---------- 数据拉取 ---------- */

async function loadData(): Promise<void> {
  try {
    summary.value = await fetchDashboardSummary();
    renderFileType();
    renderUserStorage();
  } catch {
    // 错误提示由 http 拦截器统一处理
  }
  try {
    overview.value = await fetchOverview();
  } catch {
    // 忽略单项失败，保留卡片上一次的值
  }
  try {
    const [cpu, mem] = await Promise.all([
      fetchSeries("cpu", "fine"),
      fetchSeries("mem", "fine"),
    ]);
    cpuPoints.value = cpu;
    memPoints.value = mem;
    renderTrend();
  } catch {
    // 忽略
  }
}

void loadData();
const pollTimer = setInterval(loadData, 30000);

onBeforeUnmount(() => {
  if (pollTimer) clearInterval(pollTimer);
});

/* ---------- 最近操作 ---------- */

const recentOperations = computed(() => summary.value?.recentOperations ?? []);

const ACTION_LABELS: Record<string, string> = {
  login: "登录",
  "setup.init": "系统初始化",
  "user.create": "新建用户",
  "user.delete": "删除用户",
  "user.status": "用户状态",
  "user.password": "重置密码",
  "file.upload": "上传",
  "file.write": "编辑文件",
  "file.mkdir": "新建目录",
  "file.rename": "重命名",
  "file.move": "移动",
  "file.delete": "删除",
  "file.restore": "恢复",
  "file.purge": "彻底删除",
  "file.trash.empty": "清空回收站",
  "file.trash.auto": "自动清理",
};
const actionLabel = (action: string): string => ACTION_LABELS[action] ?? action;

/** 兼容历史脏数据（principal.toString 被写入 username 的情况）。 */
const displayUser = (raw: string | null): string => {
  if (!raw) return "—";
  const matched = /username=([^,\]]+)/.exec(raw);
  return matched ? matched[1] : raw;
};

/** 审计对象取末段作为主标题（纯数字视为回收站条目编号）。 */
const resourceName = (resource: string | null): string => {
  if (!resource) return "—";
  if (/^\d+$/.test(resource)) return `回收站条目 #${resource}`;
  const segments = resource.split("/").filter(Boolean);
  return segments[segments.length - 1] || resource;
};

/** 审计对象的父级路径，作为副标题提示来源。 */
const resourceParent = (resource: string | null): string => {
  if (!resource || /^\d+$/.test(resource)) return "";
  const segments = resource.split("/").filter(Boolean);
  return segments.length > 1 ? segments.slice(0, -1).join(" / ") : "";
};

const formatDateTime = (ts: number | null): string => {
  if (!ts) return "—";
  return new Date(ts).toLocaleString("zh-CN", {
    hour12: false,
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit",
  });
};
</script>

<template>
  <div class="dashboard">
    <!-- 概览指标：一屏一眼看全，磁盘信息只在这里出现一次 -->
    <div class="kpi-row">
      <div class="kpi-card">
        <div class="kpi-card__head">
          <span class="kpi-card__label">磁盘已用</span>
          <span class="kpi-card__value">{{ pct(diskUsedPercent) }}</span>
        </div>
        <div class="kpi-card__bar">
          <span
            :style="{ width: `${Math.min(100, diskUsedPercent)}%`, background: barColor(diskUsedPercent) }"
          />
        </div>
        <div class="kpi-card__foot">
          已用 {{ formatBytes(diskUsedKb) }} · 共 {{ formatBytes(summary?.diskTotalKb ?? 0) }}
        </div>
      </div>

      <div class="kpi-card">
        <div class="kpi-card__head">
          <span class="kpi-card__label">CPU 使用率</span>
          <span class="kpi-card__value">{{ pct(cpuPercent) }}</span>
        </div>
        <div class="kpi-card__bar">
          <span
            :style="{ width: `${Math.min(100, cpuPercent)}%`, background: barColor(cpuPercent) }"
          />
        </div>
        <div class="kpi-card__foot">负载 {{ loadAvg }}</div>
      </div>

      <div class="kpi-card">
        <div class="kpi-card__head">
          <span class="kpi-card__label">内存使用率</span>
          <span class="kpi-card__value">{{ pct(memPercent) }}</span>
        </div>
        <div class="kpi-card__bar">
          <span
            :style="{ width: `${Math.min(100, memPercent)}%`, background: barColor(memPercent) }"
          />
        </div>
        <div class="kpi-card__foot">{{ memDetail }}</div>
      </div>

      <div class="kpi-card">
        <div class="kpi-card__head">
          <span class="kpi-card__label">文件 / 用户</span>
          <span class="kpi-card__value">
            {{ fileOnlyTotal }}<em>/{{ summary?.userTotal ?? 0 }}</em>
          </span>
        </div>
        <div class="kpi-card__bar kpi-card__bar--muted">
          <span :style="{ width: `${summary?.userTotal ? Math.min(100, ((summary?.userEnabled ?? 0) / summary.userTotal) * 100) : 0}%` }" />
        </div>
        <div class="kpi-card__foot">
          目录 {{ summary?.fileDirs ?? 0 }} · 已启用账号 {{ summary?.userEnabled ?? 0 }}
        </div>
      </div>
    </div>

    <!-- 趋势 + 文件构成 -->
    <div class="grid-row grid-row--main">
      <section class="panel panel--trend">
        <header class="panel__head">
          <h2>CPU / 内存趋势</h2>
          <span class="panel__sub">峰值 {{ pct(cpuPeak) }} · 30 秒采样 · {{ trendRange }}</span>
        </header>
        <div ref="trendRef" class="panel__chart" />
      </section>

      <section class="panel panel--type">
        <header class="panel__head">
          <h2>文件类型构成</h2>
          <span class="panel__sub">文件 {{ fileOnlyTotal }} · 目录 {{ summary?.fileDirs ?? 0 }}</span>
        </header>
        <div ref="fileTypeRef" class="panel__chart" />
      </section>
    </div>

    <!-- 用户排行 + 最近操作 -->
    <div class="grid-row grid-row--bottom">
      <section class="panel panel--user">
        <header class="panel__head">
          <h2>用户存储占用</h2>
          <span class="panel__sub">个人空间</span>
        </header>
        <div ref="userStorageRef" class="panel__chart" />
      </section>

      <section class="panel panel--ops">
        <header class="panel__head">
          <h2>最近操作</h2>
          <span class="panel__sub">近 {{ recentOperations.length }} 条审计记录 · 运行 {{ uptimeText }}</span>
        </header>
        <div class="panel__table">
          <el-table :data="recentOperations" size="small" height="100%">
            <el-table-column label="用户" width="96">
              <template #default="{ row }">
                <span class="ops-user">{{ displayUser(row.username) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="96">
              <template #default="{ row }">
                {{ actionLabel(row.action) }}
              </template>
            </el-table-column>
            <el-table-column label="对象" min-width="220">
              <template #default="{ row }">
                <el-tooltip
                  :content="row.resource || '—'"
                  placement="top"
                  :disabled="!row.resource"
                >
                  <div class="ops-object">
                    <span class="ops-object__name">{{ resourceName(row.resource) }}</span>
                    <span v-if="resourceParent(row.resource)" class="ops-object__path">
                      {{ resourceParent(row.resource) }}
                    </span>
                  </div>
                </el-tooltip>
              </template>
            </el-table-column>
            <el-table-column label="结果" width="76" align="center">
              <template #default="{ row }">
                <span
                  class="ops-result"
                  :class="row.result === 'success' ? 'is-ok' : 'is-bad'"
                >
                  {{ row.result === "success" ? "成功" : "失败" }}
                </span>
              </template>
            </el-table-column>
            <el-table-column label="时间" width="132" align="right">
              <template #default="{ row }">
                <span class="ops-time">{{ formatDateTime(row.createdAt) }}</span>
              </template>
            </el-table-column>
          </el-table>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.dashboard {
  display: flex;
  flex-direction: column;
  gap: 10px;
  height: calc(100vh - 92px);
  padding: 4px 14px 12px;
  overflow: hidden;
  box-sizing: border-box;
}

/* ---------- KPI ---------- */

.kpi-row {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  flex-shrink: 0;
}

.kpi-card {
  padding: 10px 14px 9px;
  border: 1px solid rgba(126, 210, 255, 0.18);
  border-radius: 12px;
  background: linear-gradient(160deg, rgba(8, 26, 54, 0.72), rgba(4, 16, 38, 0.78));
  backdrop-filter: blur(10px);
  transition: border-color 0.25s ease;
}

.kpi-card:hover {
  border-color: rgba(212, 175, 55, 0.45);
}

.kpi-card__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
}

.kpi-card__label {
  color: rgba(159, 198, 234, 0.8);
  font-size: 11.5px;
  letter-spacing: 0.5px;
  white-space: nowrap;
}

.kpi-card__value {
  color: #eaf6ff;
  font-size: 20px;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
  line-height: 1.2;
}

.kpi-card__value em {
  font-style: normal;
  font-size: 13px;
  font-weight: 500;
  color: rgba(159, 198, 234, 0.75);
}

.kpi-card__bar {
  height: 4px;
  margin: 6px 0 5px;
  border-radius: 3px;
  background: rgba(126, 210, 255, 0.1);
  overflow: hidden;
}

.kpi-card__bar > span {
  display: block;
  height: 100%;
  border-radius: 3px;
  transition: width 0.5s ease;
}

.kpi-card__bar--muted > span {
  background: linear-gradient(90deg, rgba(201, 168, 255, 0.55), rgba(201, 168, 255, 0.85));
}

.kpi-card__foot {
  color: rgba(159, 198, 234, 0.62);
  font-size: 11px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* ---------- 面板通用 ---------- */

.grid-row {
  display: grid;
  gap: 10px;
  min-height: 0;
}

.grid-row--main {
  flex: 1.15 1 0;
  grid-template-columns: minmax(0, 1.9fr) minmax(0, 1fr);
}

.grid-row--bottom {
  flex: 1 1 0;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.9fr);
}

.panel {
  display: flex;
  flex-direction: column;
  min-height: 0;
  border: 1px solid rgba(126, 210, 255, 0.18);
  border-radius: 12px;
  background: linear-gradient(160deg, rgba(8, 26, 54, 0.72), rgba(4, 16, 38, 0.78));
  backdrop-filter: blur(10px);
  box-shadow: 0 8px 32px rgba(2, 10, 26, 0.45);
  overflow: hidden;
}

.panel__head {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  padding: 9px 14px 8px;
  border-bottom: 1px solid rgba(212, 175, 55, 0.2);
  flex-shrink: 0;
}

.panel__head h2 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: #eaf6ff;
  letter-spacing: 0.5px;
}

.panel__sub {
  font-size: 11px;
  color: rgba(159, 198, 234, 0.6);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.panel__chart {
  flex: 1;
  min-height: 0;
  width: 100%;
}

.panel__empty {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: center;
  margin: 0;
  color: rgba(159, 198, 234, 0.45);
  font-size: 12px;
}

.panel__table {
  flex: 1;
  min-height: 0;
  padding: 2px 8px 6px;
  overflow: hidden;
}

/* ---------- 操作表 ---------- */

.panel__table :deep(.el-table) {
  --el-table-bg-color: transparent;
  --el-table-tr-bg-color: transparent;
  --el-table-header-bg-color: rgba(110, 200, 255, 0.06);
  --el-table-header-text-color: #9fc6ea;
  --el-table-border-color: rgba(126, 210, 255, 0.08);
  --el-table-row-hover-bg-color: rgba(110, 200, 255, 0.08);
  --el-table-text-color: #cfe7f8;
  background: transparent;
  font-size: 12px;
}

.panel__table :deep(.el-table__inner-wrapper::before) {
  display: none;
}

.panel__table :deep(.el-table th.el-table__cell) {
  font-weight: 500;
  font-size: 11.5px;
}

.panel__table :deep(.el-table td.el-table__cell) {
  padding: 6px 0;
  border-bottom-color: rgba(126, 210, 255, 0.06);
}

.ops-user {
  color: #eaf6ff;
  font-weight: 500;
}

.ops-object {
  display: flex;
  align-items: baseline;
  gap: 8px;
  min-width: 0;
}

.ops-object__name {
  color: #cfe7f8;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  flex-shrink: 1;
}

.ops-object__path {
  color: rgba(159, 198, 234, 0.42);
  font-size: 11px;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  flex-shrink: 2;
}

.ops-result {
  font-size: 11.5px;
  font-weight: 500;
  padding: 1px 7px;
  border-radius: 4px;
}

.ops-result.is-ok {
  color: #67e0a3;
  background: rgba(103, 224, 163, 0.12);
}

.ops-result.is-bad {
  color: #ff8a80;
  background: rgba(255, 138, 128, 0.12);
}

.ops-time {
  color: rgba(159, 198, 234, 0.6);
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
}

@media (max-width: 1200px) {
  .kpi-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .grid-row--main,
  .grid-row--bottom {
    grid-template-columns: minmax(0, 1fr);
    flex: none;
  }

  .dashboard {
    height: auto;
    overflow: auto;
  }

  .panel__chart {
    height: 220px;
    flex: none;
  }
}
</style>
