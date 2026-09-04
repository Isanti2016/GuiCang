import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import ElementPlus from "element-plus";
import * as ElementPlusIconsVue from "@element-plus/icons-vue";
import FileView from "@/views/FileView.vue";
import router from "@/router";
import * as fileApi from "@/api/file";

vi.mock("@/api/file", () => ({
  deleteFile: vi.fn(),
  downloadFileAsBlob: vi.fn(),
  downloadZip: vi.fn(),
  findDuplicates: vi.fn(),
  listVersions: vi.fn(),
  restoreVersion: vi.fn(),
  listFiles: vi.fn(),
  mkdir: vi.fn(),
  moveFile: vi.fn(),
  mySpace: vi.fn(),
  readText: vi.fn(),
  renameFile: vi.fn(),
  searchContent: vi.fn(),
  searchFiles: vi.fn(),
  streamUrl: vi.fn(() => ""),
  thumbnailUrl: vi.fn(() => ""),
  completeChunkUpload: vi.fn(),
  chunkStatus: vi.fn(),
  uploadChunk: vi.fn(),
  uploadWithProgress: vi.fn(),
  writeText: vi.fn(),
}));

vi.mock("@/api/share", () => ({ createShare: vi.fn() }));
vi.mock("@/api/favorite", () => ({
  addFavorite: vi.fn(),
  listFavorites: vi.fn(),
  removeFavorite: vi.fn(),
}));

vi.mock("element-plus", async (importOriginal) => {
  const actual = await importOriginal<typeof import("element-plus")>();
  return {
    ...actual,
    ElMessage: { success: vi.fn(), error: vi.fn(), info: vi.fn(), warning: vi.fn() },
    ElMessageBox: {
      confirm: vi.fn(),
      prompt: vi.fn(),
      alert: vi.fn(),
    },
  };
});

describe("FileView 我的空间", () => {
  beforeEach(async () => {
    setActivePinia(createPinia());
    localStorage.clear();
    vi.clearAllMocks();
    vi.mocked(fileApi.listFiles).mockResolvedValue([]);
    vi.mocked(fileApi.mySpace).mockResolvedValue("personal/alice");
    await router.replace("/");
    await router.isReady();
  });

  function mountView() {
    return mount(FileView, {
      global: {
        plugins: [createPinia(), router, ElementPlus],
        components: ElementPlusIconsVue,
      },
    });
  }

  it("侧边栏渲染我的空间入口", async () => {
    const wrapper = mountView();
    await flushPromises();
    const item = wrapper.find('[data-testid="my-space"]');
    expect(item.exists()).toBe(true);
    expect(item.text()).toContain("我的空间");
    expect(wrapper.text()).not.toContain(">个人<");
  });

  it("点击我的空间直达 personal/<用户>", async () => {
    const wrapper = mountView();
    await flushPromises();
    vi.mocked(fileApi.listFiles).mockClear();

    await wrapper.find('[data-testid="my-space"]').trigger("click");
    await flushPromises();

    expect(fileApi.mySpace).toHaveBeenCalled();
    expect(fileApi.listFiles).toHaveBeenCalledWith("personal/alice");
  });

  it("个人目录未初始化时展示空态提示", async () => {
    const wrapper = mountView();
    await flushPromises();
    // 仅让「我的空间」导航时的 listFiles 失败（挂载期初始加载保持成功）
    vi.mocked(fileApi.listFiles).mockRejectedValue(new Error("目录不存在: personal/alice"));

    await wrapper.find('[data-testid="my-space"]').trigger("click");
    await flushPromises();

    const empty = wrapper.find(".el-empty__description");
    expect(empty.exists()).toBe(true);
    expect(empty.text()).toContain("个人空间尚未初始化");
  });
});
