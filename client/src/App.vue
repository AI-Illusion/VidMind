<template>
  <div class="app-stage">
    <div class="ambient-grid" aria-hidden="true"></div>
    <div class="ambient-glow ambient-glow-left" aria-hidden="true"></div>
    <div class="ambient-glow ambient-glow-right" aria-hidden="true"></div>

    <header class="navbar">
      <div class="nav-content">
        <div class="brand">
          <span class="brand-mark" aria-hidden="true">
            <svg width="20" height="20" viewBox="0 0 24 24" fill="none">
              <path
                d="M12 2.5L21 7.5V16.5L12 21.5L3 16.5V7.5L12 2.5Z"
                stroke="currentColor"
                stroke-width="1.8"
                stroke-linejoin="round"
              />
              <path d="M10 8.8L16 12L10 15.2V8.8Z" fill="currentColor" />
            </svg>
          </span>
          <span class="brand-name">VidMind</span>
          <span class="beta-badge">AGENT</span>
        </div>

        <div class="nav-controls">
          <div
            class="status-pill"
            :class="{ 'is-active': uploading || activeTasks.length > 0, 'is-offline': isOffline }"
            role="status"
            aria-live="polite"
          >
            <span class="status-dot"></span>
            <span class="status-text">{{ systemStatusText }}</span>
          </div>

          <button
            type="button"
            class="theme-btn"
            :title="theme === 'dark' ? '切换到浅色模式' : '切换到深色模式'"
            :aria-label="theme === 'dark' ? '切换到浅色模式' : '切换到深色模式'"
            @click="toggleTheme"
          >
            <svg
              v-if="theme === 'dark'"
              width="17"
              height="17"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="1.85"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <circle cx="12" cy="12" r="4"></circle>
              <line x1="12" y1="2" x2="12" y2="4"></line>
              <line x1="12" y1="20" x2="12" y2="22"></line>
              <line x1="4.93" y1="4.93" x2="6.34" y2="6.34"></line>
              <line x1="17.66" y1="17.66" x2="19.07" y2="19.07"></line>
              <line x1="2" y1="12" x2="4" y2="12"></line>
              <line x1="20" y1="12" x2="22" y2="12"></line>
              <line x1="4.93" y1="19.07" x2="6.34" y2="17.66"></line>
              <line x1="17.66" y1="6.34" x2="19.07" y2="4.93"></line>
            </svg>
            <svg
              v-else
              width="17"
              height="17"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="1.85"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <path d="M21 12.79A9 9 0 1 1 11.21 3 7 7 0 0 0 21 12.79z"></path>
            </svg>
          </button>

          <button v-if="!currentUser" class="auth-btn" @click="openAuthModal">
            <svg
              width="15"
              height="15"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <path d="M20 21v-2a4 4 0 0 0-4-4H8a4 4 0 0 0-4 4v2"></path>
              <circle cx="12" cy="7" r="4"></circle>
            </svg>
            <span>登录 / 注册</span>
          </button>

          <div v-else class="user-profile">
            <span class="user-avatar" aria-hidden="true">{{ userInitial }}</span>
            <span class="user-name">{{ currentUser.nickname }}</span>
            <button class="logout-btn" title="退出登录" aria-label="退出登录" @click="logout">
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="1.9"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"></path>
                <polyline points="16 17 21 12 16 7"></polyline>
                <line x1="21" y1="12" x2="9" y2="12"></line>
              </svg>
            </button>
          </div>
        </div>
      </div>
    </header>

    <transition name="toast-pop">
      <div
        v-if="message"
        class="notification-bar"
        :class="{ error: messageIsError }"
        :role="messageIsError ? 'alert' : 'status'"
        :aria-live="messageIsError ? 'assertive' : 'polite'"
        :title="messageIsError ? '点击关闭这条提示' : null"
        @click="dismissMessage"
      >
        {{ message }}
      </div>
    </transition>

    <main class="main-container">
      <section class="studio-hero">
        <div class="hero-editorial">
          <div class="hero-eyebrow">
            <span class="eyebrow-dot"></span>
            <span>VIDMIND STUDIO · VIDEO AGENT</span>
          </div>
          <h1 class="slogan-main">
            长视频，拆解为<br />
            <span class="slogan-highlight">可溯源的知识库</span>
          </h1>
          <p class="slogan-sub">
            并发提取语音与画面文字，生成带关键帧插图和公式的精讲学习笔记，并在多个视频之间随时发起跨视频向量问答。
          </p>

          <div class="hero-metrics">
            <div class="metric-tile">
              <strong>{{ currentUser ? `${list.length} 个` : '3.1×' }}</strong>
              <span>{{ currentUser ? '已导入视频' : '虚拟线程并发提速' }}</span>
            </div>
            <button
              v-if="currentUser && list.length > 0"
              type="button"
              class="metric-tile interactive"
              @click="showKbModal = true"
            >
              <strong>RAG 问答 →</strong>
              <span>跨视频语义检索</span>
            </button>
            <div v-else class="metric-tile">
              <strong>1024 维</strong>
              <span>Qdrant 跨视频 RAG</span>
            </div>
            <div class="metric-tile">
              <strong>Claim 级</strong>
              <span>时间戳证据核验</span>
            </div>
          </div>

          <div v-if="!currentUser" class="hero-cta-row">
            <button type="button" class="hero-primary-cta" @click="openAuthModal">
              <span>登录 / 注册开启工作台</span>
              <svg
                width="15"
                height="15"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2.2"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <line x1="5" y1="12" x2="19" y2="12"></line>
                <polyline points="12 5 19 12 12 19"></polyline>
              </svg>
            </button>
            <a class="hero-demo-link" href="/?demo">先看交互演示</a>
          </div>
        </div>

        <div class="hero-ingest">
          <UploadPanel
            v-model="videoUrl"
            :uploading="uploading"
            :upload-progress="uploadProgress"
            :cancellable="!!uploadAbort"
            :resume-hint="resumeHint"
            @select="startUpload"
            @import-url="handleUrlUpload"
            @cancel="cancelUpload"
            @resume="resumeUpload"
            @discard="discardResumableUpload"
          />
        </div>
      </section>

      <div v-if="audioDownload" class="floating-action-row">
        <button type="button" class="secondary-btn" @click="audioDownload.abort()">
          取消音频下载 {{ audioBytes ? formatBytes(audioBytes) : '' }}
        </button>
      </div>

      <section v-if="currentUser && list.length > 0" class="rag-spotlight">
        <div class="rag-spotlight-left">
          <span class="rag-icon-badge" aria-hidden="true">
            <svg
              width="20"
              height="20"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="1.9"
              stroke-linecap="round"
              stroke-linejoin="round"
            >
              <path d="M12 2l2.4 7.2L22 12l-7.6 2.8L12 22l-2.4-7.2L2 12l7.6-2.8L12 2z"></path>
            </svg>
          </span>
          <div class="rag-copy">
            <div class="rag-title-line">
              <strong>跨视频知识库问答</strong>
              <span class="rag-pill">MULTI-VIDEO RAG</span>
            </div>
            <p>
              在你的
              {{ list.length }} 个视频中联合检索语音与板书画面，自动横向对比并一键回跳原片时间点
            </p>
          </div>
        </div>
        <button type="button" class="kb-trigger-btn" @click="showKbModal = true">
          <span>发起跨视频提问</span>
          <svg
            width="15"
            height="15"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="2.2"
            stroke-linecap="round"
            stroke-linejoin="round"
          >
            <line x1="5" y1="12" x2="19" y2="12"></line>
            <polyline points="12 5 19 12 12 19"></polyline>
          </svg>
        </button>
      </section>

      <section v-if="list.length > 0 || searchQuery" class="workspace-section">
        <div class="section-header">
          <div class="library-title">
            <h3>视频资料库</h3>
            <span class="count-chip">{{ visibleList.length }} / {{ list.length }}</span>
            <div class="status-filter-group" role="group" aria-label="按状态筛选">
              <button
                type="button"
                :class="{ active: statusFilter === 'ALL' }"
                @click="statusFilter = 'ALL'"
              >
                全部
              </button>
              <button
                type="button"
                :class="{ active: statusFilter === 'READY' }"
                @click="statusFilter = 'READY'"
              >
                已就绪
              </button>
              <button
                type="button"
                :class="{ active: statusFilter === 'BUSY' }"
                @click="statusFilter = 'BUSY'"
              >
                处理中
              </button>
            </div>
          </div>

          <div class="library-tools">
            <label class="library-search">
              <svg
                width="16"
                height="16"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
                stroke-linecap="round"
              >
                <circle cx="11" cy="11" r="8"></circle>
                <line x1="21" y1="21" x2="16.65" y2="16.65"></line>
              </svg>
              <input
                v-model="searchQuery"
                type="search"
                placeholder="搜索视频名称…"
                aria-label="搜索视频名称"
              />
            </label>
            <div class="view-toggle" role="group" aria-label="切换资料库布局">
              <button
                type="button"
                :class="{ active: viewMode === 'grid' }"
                title="网格视图"
                aria-label="网格视图"
                @click="viewMode = 'grid'"
              >
                <svg
                  width="15"
                  height="15"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="2"
                >
                  <rect x="3" y="3" width="7" height="7" rx="1"></rect>
                  <rect x="14" y="3" width="7" height="7" rx="1"></rect>
                  <rect x="3" y="14" width="7" height="7" rx="1"></rect>
                  <rect x="14" y="14" width="7" height="7" rx="1"></rect>
                </svg>
              </button>
              <button
                type="button"
                :class="{ active: viewMode === 'list' }"
                title="列表视图"
                aria-label="列表视图"
                @click="viewMode = 'list'"
              >
                <svg
                  width="15"
                  height="15"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="2"
                  stroke-linecap="round"
                >
                  <line x1="8" y1="6" x2="21" y2="6"></line>
                  <line x1="8" y1="12" x2="21" y2="12"></line>
                  <line x1="8" y1="18" x2="21" y2="18"></line>
                  <circle cx="4" cy="6" r="1"></circle>
                  <circle cx="4" cy="12" r="1"></circle>
                  <circle cx="4" cy="18" r="1"></circle>
                </svg>
              </button>
            </div>
          </div>
        </div>
        <div class="card-grid" :class="{ 'is-list': viewMode === 'list' }">
          <MediaCard
            v-for="item in visibleList"
            :key="item.id"
            :item="item"
            :task="activeTaskByMedia.get(String(item.id))"
            :deleting="deletingId === item.id"
            @delete="deleteItem"
            @download="downloadAudio"
            @transcribe="transcribe"
            @analyze="openAgent"
          />
        </div>
        <div v-if="hasMore" class="load-more-row">
          <button
            class="secondary-btn"
            type="button"
            :disabled="listLoading"
            @click="fetchList({ more: true })"
          >
            {{ listLoading ? '正在加载…' : '加载更多视频' }}
          </button>
        </div>
        <div v-if="visibleList.length === 0" class="library-empty">
          <p v-if="searchQuery">没有找到“{{ searchQuery }}”</p>
          <p v-else>当前筛选条件下暂无视频</p>
          <button type="button" @click="resetLibraryFilters">重置筛选</button>
        </div>
      </section>

      <section v-if="!currentUser && !list.length" class="bento-showcase" aria-label="核心能力">
        <div class="bento-card">
          <div class="bento-index">01 · STUDY GUIDE</div>
          <h4>图文精讲与公式排版</h4>
          <p>自动提取关键板书帧并动态嵌入正文，支持 KaTeX 数学公式渲染与点击时间戳直达原片。</p>
          <div class="bento-preview">
            <span class="mini-pill">02:15</span>
            <span class="mini-line">Softmax(QKᵀ / √dₖ) · 关键帧卡片</span>
          </div>
        </div>

        <div class="bento-card">
          <div class="bento-index">02 · VIDEO AGENT</div>
          <h4>按知识点组织图文笔记</h4>
          <p>Agent 按需回看画面、查找原话和审阅章节。你可以单独改写一节，保留其他内容。</p>
          <div class="bento-preview">
            <span class="mini-pill ok">按需补证</span>
            <span class="mini-line">查看原文 · 修订章节</span>
          </div>
        </div>

        <div class="bento-card">
          <div class="bento-index">03 · MULTI-VIDEO RAG</div>
          <h4>跨视频语义知识库</h4>
          <p>基于 Qdrant 1024 维向量索引与多租户归属隔离，跨中英文长视频横向对比并精准溯源。</p>
          <div class="bento-preview">
            <span class="mini-pill cyan">Qdrant</span>
            <span class="mini-line">跨视频召回 · 点击直达片段</span>
          </div>
        </div>
      </section>

      <div
        v-if="currentUser && (listError || (!list.length && !searchQuery))"
        class="library-empty"
        role="status"
      >
        <p>
          {{
            listLoading
              ? '正在加载视频资料库…'
              : listError || '还没有视频，上传本地文件或粘贴视频链接即可开始分析。'
          }}
        </p>
        <button
          v-if="listError"
          type="button"
          :disabled="listLoading"
          @click="fetchList({ notify: true })"
        >
          重新加载
        </button>
      </div>

      <div class="sidebar-backdrop" v-if="sidebar.visible" @click="closeSidebar"></div>
      <div
        ref="sidebarPanel"
        class="sidebar-panel"
        :class="{ 'is-open': sidebar.visible }"
        :inert="!sidebar.visible"
        role="dialog"
        aria-modal="true"
        tabindex="-1"
        :aria-label="sidebar.title || '任务详情'"
        @keydown="trapPanelFocus($event, sidebarPanel)"
      >
        <div class="sidebar-header">
          <div class="sidebar-title">
            <span class="icon" v-if="sidebar.type === 'ai'">
              <svg
                width="24"
                height="24"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="1.5"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M2 12h2"></path>
                <path d="M20 12h2"></path>
                <path d="M12 2v2"></path>
                <path d="M12 20v2"></path>
                <path d="M20.2 6.47l-1.4 1.4"></path>
                <path d="M15.9 5.35l-1.4-1.4"></path>
                <path d="M9 11a3 3 0 1 0 6 0a3 3 0 0 0-6 0"></path>
              </svg>
            </span>
            <span class="icon" v-else>
              <svg
                width="24"
                height="24"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="1.5"
                stroke-linecap="round"
                stroke-linejoin="round"
              >
                <path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"></path>
                <polyline points="14 2 14 8 20 8"></polyline>
                <line x1="16" y1="13" x2="8" y2="13"></line>
                <line x1="16" y1="17" x2="8" y2="17"></line>
                <polyline points="10 9 9 9 8 9"></polyline>
              </svg>
            </span>
            {{ sidebar.title }}
          </div>
          <button class="close-btn" @click="closeSidebar" aria-label="关闭分析面板">
            <svg
              width="18"
              height="18"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              stroke-linecap="round"
            >
              <line x1="18" y1="6" x2="6" y2="18"></line>
              <line x1="6" y1="6" x2="18" y2="18"></line>
            </svg>
          </button>
        </div>
        <div ref="sidebarBody" class="sidebar-body">
          <div
            v-if="
              sidebar.type === 'ai' &&
              (sidebar.playbackUrl || sidebar.playbackLoading || sidebar.playbackError)
            "
            class="video-evidence"
          >
            <video
              v-if="sidebar.playbackUrl"
              ref="videoPlayer"
              :src="sidebar.playbackUrl"
              controls
              playsinline
              preload="metadata"
              @error="handlePlaybackError"
            ></video>
            <div v-else-if="sidebar.playbackLoading" class="video-evidence-loading">
              正在载入原视频...
            </div>
            <div v-else-if="sidebar.playbackError" class="video-evidence-error" role="alert">
              <span>{{ sidebar.playbackError }}</span>
              <button type="button" @click="retryPlayback">重新加载</button>
            </div>
            <p v-if="sidebar.playbackUrl">点击分析结果中的时间戳，可跳转到对应画面</p>
          </div>
          <details
            v-if="sidebar.visible && sidebar.type === 'ai' && !sidebar.loading"
            :key="sidebar.mediaId"
            class="agent-meta-block document-history"
            @toggle="toggleHistory"
          >
            <summary>文稿历史 · 所有分析目标</summary>
            <template v-if="sidebar.history">
              <p v-if="sidebar.history.loading" role="status">正在读取文稿…</p>
              <p v-else-if="sidebar.history.error" role="alert">{{ sidebar.history.error }}</p>
              <p v-else-if="!sidebar.history.entries?.length">还没有历史文稿。</p>
              <p v-else>最近 30 份文稿只供查阅，不会改动当前分析。</p>
              <button
                v-for="entry in sidebar.history.entries"
                :key="entry.id"
                type="button"
                class="plan-edit-trigger"
                :aria-pressed="sidebar.history.selected?.id === entry.id"
                @click="browseHistory(entry)"
              >
                {{ entry.archived ? '迁移归档 · ' : ''
                }}{{ entry.createdAt.replace('T', ' ').slice(0, 16) }} · {{ entry.title }}
              </button>
              <template v-if="sidebar.history.markdown">
                <div class="result-actions">
                  <button
                    type="button"
                    @click="
                      exportDocument(sidebar.history.markdown, '-v' + sidebar.history.selected.id)
                    "
                  >
                    导出此版本
                  </button>
                  <button type="button" @click="browseHistory()">收起预览</button>
                </div>
                <div
                  class="markdown-content"
                  v-html="renderMarkdown(sidebar.history.markdown)"
                  @click="seekEvidence"
                ></div>
              </template>
            </template>
          </details>
          <div v-if="sidebar.type === 'ai' && sidebar.mode === 'compose'" class="agent-composer">
            <div class="mode-segmented" role="tablist" aria-label="分析模式">
              <button
                v-for="m in analysisModes"
                :key="m.value"
                type="button"
                role="tab"
                :aria-selected="sidebar.analysisMode === m.value"
                :class="['mode-segment', { active: sidebar.analysisMode === m.value }]"
                @click="selectAnalysisMode(m.value)"
              >
                <strong>{{ m.title }}</strong>
                <span>{{ m.description }}</span>
              </button>
            </div>
            <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
            <textarea
              v-model="sidebar.goal"
              aria-label="分析目标"
              maxlength="500"
              placeholder="输入你想重点提炼的方向；留空则自动按视频类型生成图文精讲或重点概览（Ctrl / ⌘ + Enter 提交）"
              @keydown.ctrl.enter.prevent="submitAgent"
              @keydown.meta.enter.prevent="submitAgent"
            ></textarea>
            <p v-if="sidebar.goal.length > 400" class="field-counter">
              已输入 {{ sidebar.goal.length }} / 500 字
            </p>
            <div class="goal-chips" aria-label="快捷提炼方向">
              <span class="goal-chips-label">快捷方向</span>
              <div class="goal-chips-list">
                <button
                  v-for="chip in goalChips"
                  :key="chip.title"
                  type="button"
                  class="goal-chip"
                  @click="sidebar.goal = chip.prompt"
                >
                  {{ chip.title }}
                </button>
              </div>
            </div>
            <button
              type="button"
              class="agent-run-btn"
              :disabled="sidebar.loading"
              @click="submitAgent"
            >
              {{ sidebar.error ? '重新分析' : '开始分析' }}
            </button>
          </div>

          <div v-else-if="sidebar.loading" class="agent-running">
            <ol v-if="sidebar.actions.length" class="agent-meta-block" aria-label="最近工具调用">
              <li v-for="(step, index) in sidebar.actions" :key="index">{{ step }}</li>
            </ol>
            <div class="loading-state">
              <div class="quantum-loader small"></div>
              <p aria-live="polite">{{ loadingHeadline }}</p>
              <p v-if="sidebar.streamOffline" class="stream-offline" role="status">
                连接中断，正在自动重连（第 {{ sidebar.streamRetry }} 次）· 任务仍在服务端继续
              </p>
              <p class="loading-hint">可以关闭本面板，任务会在后台继续，完成后会通知你</p>
            </div>
            <div v-if="sidebar.plan?.tasks?.length" class="agent-meta-block">
              <span class="meta-label">修订要求</span>
              <ol>
                <li v-for="task in sidebar.plan.tasks" :key="task">{{ task }}</li>
              </ol>
            </div>
            <AgentDiagnostics title="已完成阶段" :trace-stages="traceStages" />
          </div>

          <div v-else>
            <div v-if="sidebar.type === 'ai'">
              <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
              <div class="result-actions">
                <button type="button" @click="startNewAnalysis">更换产物</button>
                <button type="button" :disabled="!sidebar.content" @click="copyResult">
                  复制结果
                </button>
                <button type="button" :disabled="!sidebar.content" @click="downloadResult">
                  导出 Markdown
                </button>
              </div>
              <div class="evidence-search">
                <div class="evidence-search-form">
                  <input
                    v-model="sidebar.evidenceQuery"
                    aria-label="视频证据检索"
                    maxlength="500"
                    placeholder="定位 PPT、字幕、代码或某段讲解"
                    @keyup.enter="searchEvidence"
                  />
                  <button
                    type="button"
                    :disabled="sidebar.evidenceLoading || !sidebar.evidenceQuery.trim()"
                    @click="searchEvidence"
                  >
                    {{ sidebar.evidenceLoading ? '检索中' : '定位证据' }}
                  </button>
                </div>
                <p v-if="sidebar.evidenceError" class="evidence-search-error" aria-live="polite">
                  {{ sidebar.evidenceError }}
                </p>
                <div
                  v-if="sidebar.evidenceResults.length"
                  class="evidence-search-results"
                  aria-live="polite"
                >
                  <button
                    v-for="hit in sidebar.evidenceResults"
                    :key="`${hit.startMs}-${hit.endMs}`"
                    type="button"
                    :title="hit.snippet || '该时间段暂无可展示文本'"
                    @click="focusEvidence(hit)"
                  >
                    <strong>{{ formatEvidenceTime(hit.startMs) }}</strong>
                    <small>{{ hit.source || '视频证据' }}</small>
                    <span>{{ hit.snippet || '该时间段暂无可展示文本' }}</span>
                    <span v-if="hit.expanded" class="evidence-full">{{ hit.expanded }}</span>
                  </button>
                </div>
              </div>
              <div class="markdown-content" v-html="renderedMarkdown" @click="seekEvidence"></div>
              <details
                v-if="
                  sidebar.plan?.tasks?.length ||
                  sidebar.documents?.chapters?.length ||
                  traceStages.length
                "
                class="agent-inspector"
              >
                <summary>分析详情</summary>
                <div class="agent-inspector-content">
                  <div
                    v-if="sidebar.plan?.tasks?.length || sidebar.documents?.chapters?.length"
                    class="agent-meta-block"
                  >
                    <span class="meta-label">文稿章节</span>
                    <div v-if="sidebar.editingPlan" class="plan-editor">
                      <label v-if="sidebar.documents?.chapters?.length"
                        >修订范围
                        <select v-model="sidebar.revisionTarget">
                          <option value="">全文</option>
                          <option
                            v-for="chapter in sidebar.documents.chapters"
                            :key="chapter.id"
                            :value="chapter.id"
                          >
                            {{ chapter.heading }}
                          </option>
                        </select>
                      </label>
                      <div
                        v-for="(_, index) in sidebar.planDraft"
                        :key="index"
                        class="plan-editor-row"
                      >
                        <input
                          v-model="sidebar.planDraft[index]"
                          placeholder="输入修订要求，如：补充公式推导或精简案例"
                          maxlength="500"
                          :aria-label="`修订要求 ${index + 1}`"
                        />
                        <button
                          v-if="sidebar.planDraft.length > 1"
                          type="button"
                          title="删除修订要求"
                          @click="removePlanTask(index)"
                        >
                          ×
                        </button>
                      </div>
                      <button
                        v-if="sidebar.planDraft.length < 5"
                        type="button"
                        @click="addPlanTask"
                      >
                        添加修订要求
                      </button>
                      <div class="plan-editor-actions">
                        <button type="button" @click="cancelPlanEdit">取消</button>
                        <button
                          type="button"
                          :disabled="sidebar.rerunLoading"
                          @click="rerunWithPlan"
                        >
                          {{ sidebar.rerunLoading ? '提交中' : '提交修订' }}
                        </button>
                      </div>
                    </div>
                    <template v-else>
                      <ol v-if="sidebar.documents?.chapters?.length">
                        <li v-for="chapter in sidebar.documents.chapters" :key="chapter.id">
                          {{ chapter.heading }}
                        </li>
                      </ol>
                      <ol v-else>
                        <li v-for="task in sidebar.plan.tasks" :key="task">{{ task }}</li>
                      </ol>
                      <button type="button" class="plan-edit-trigger" @click="startPlanEdit">
                        修订文稿
                      </button>
                    </template>
                  </div>
                  <AgentDiagnostics :trace-stages="traceStages" :evaluation="sidebar.evaluation" />
                </div>
              </details>
              <div class="follow-up-box">
                <textarea
                  v-model="sidebar.followUp"
                  aria-label="基于视频继续追问"
                  maxlength="500"
                  placeholder="基于视频继续追问...（Ctrl / ⌘ + Enter 发送）"
                  @keydown.ctrl.enter.prevent="submitFollowUp"
                  @keydown.meta.enter.prevent="submitFollowUp"
                ></textarea>
                <button
                  :disabled="sidebar.followUpLoading || !sidebar.followUp.trim()"
                  @click="submitFollowUp"
                >
                  {{ sidebar.followUpLoading ? '分析中' : '追问' }}
                </button>
              </div>
              <div class="feedback-row">
                <span>这个结果有帮助吗？</span>
                <button
                  :disabled="sidebar.feedbackLoading"
                  :class="{ active: sidebar.feedback === 1 }"
                  :aria-pressed="sidebar.feedback === 1"
                  @click="sendFeedback(1)"
                  title="有帮助"
                >
                  赞
                </button>
                <button
                  :disabled="sidebar.feedbackLoading"
                  :class="{ active: sidebar.feedback === -1 }"
                  :aria-pressed="sidebar.feedback === -1"
                  @click="sendFeedback(-1)"
                  title="需改进"
                >
                  踩
                </button>
              </div>
            </div>
            <div v-else class="text-content">
              <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
              <template v-if="sidebar.content">
                <div class="result-actions">
                  <button type="button" @click="copyResult">复制全文</button>
                  <button type="button" @click="downloadResult">导出文本</button>
                </div>
                <p class="text-meta">{{ transcriptMeta }}</p>
                <pre>{{ sidebar.content }}</pre>
              </template>
              <p v-else-if="!sidebar.error" class="text-meta">这个视频还没有可展示的转写文本。</p>
            </div>
          </div>
        </div>
      </div>

      <KnowledgeBaseModal
        :visible="showKbModal"
        :videos="list"
        @close="showKbModal = false"
        @jump="jumpFromKnowledgeBase"
      />

      <AuthDialog
        v-if="showAuthModal"
        v-model="authForm"
        :auth-mode="authMode"
        :auth-error="authError"
        :auth-message="authMessage"
        :auth-loading="authLoading"
        :trap-panel-focus="trapPanelFocus"
        @close="closeAuthModal"
        @submit="handleAuth"
        @switch="switchAuthMode()"
      />
    </main>
  </div>
</template>

<script setup>
import { useAudioDownload } from './useAudioDownload.js'
import { formatBytes } from './chunkUpload.js'
import UploadPanel from './components/UploadPanel.vue'
import { renderMarkdown } from './markdown.js'
import AgentDiagnostics from './components/AgentDiagnostics.vue'
import { useVideoUpload } from './useVideoUpload.js'
import AuthDialog from './components/AuthDialog.vue'
import { computed, nextTick, ref, watch, onMounted, onUnmounted } from 'vue'
import { apiRequest, captureAuthSession, clearAuthToken, hasAuthToken, setAuthToken } from './api'
import { createTaskStreams } from './taskEvents'
import { useAnalysisWorkspace } from './useAnalysisWorkspace'
import MediaCard from './components/MediaCard.vue'
import KnowledgeBaseModal from './components/KnowledgeBaseModal.vue'

// --- 变量定义 ---
const THEME_STORAGE_KEY = 'vidmind:theme'
const MESSAGE_TIMEOUT_MS = 4000
const theme = ref(
  typeof localStorage !== 'undefined' && localStorage.getItem(THEME_STORAGE_KEY) === 'light'
    ? 'light'
    : 'dark',
)
const applyTheme = (mode) => {
  if (typeof document === 'undefined') return
  document.documentElement.setAttribute('data-theme', mode)
  const meta = document.querySelector('meta[name="theme-color"]')
  if (meta) meta.setAttribute('content', mode === 'light' ? '#f7f8fc' : '#09090b')
  try {
    localStorage.setItem(THEME_STORAGE_KEY, mode)
  } catch {}
}
const toggleTheme = () => {
  theme.value = theme.value === 'dark' ? 'light' : 'dark'
  applyTheme(theme.value)
}
const userInitial = computed(() => {
  const name = currentUser.value?.nickname || currentUser.value?.username || 'U'
  return String(name).trim().charAt(0).toUpperCase() || 'U'
})
const message = ref('')
const messageIsError = ref(false)
const list = ref([])
const listLoading = ref(false)
const listError = ref('')
let listRequestVersion = 0
let authRequestVersion = 0
const searchQuery = ref('')
const statusFilter = ref('ALL')
const viewMode = ref('grid')
const resetLibraryFilters = () => {
  searchQuery.value = ''
  statusFilter.value = 'ALL'
}
const videoPlayer = ref(null)
const sidebarPanel = ref(null)
const sidebarBody = ref(null)

const deletingId = ref(null)
const isOffline = ref(typeof navigator !== 'undefined' && navigator.onLine === false)
const activeTasks = ref([])
const elapsedSeconds = ref(0)
const visibleList = computed(() => {
  const query = searchQuery.value.trim().toLocaleLowerCase()
  return list.value.filter((item) => {
    if (query && !item.filename?.toLocaleLowerCase().includes(query)) return false
    const hasTask = activeTaskByMedia.value.has(String(item.id))
    if (statusFilter.value === 'READY') return item.status === 'COMPLETED' && !hasTask
    if (statusFilter.value === 'BUSY') return hasTask || item.status === 'PROCESSING'
    return true
  })
})
const currentUser = ref(null)
const showAuthModal = ref(false)
const showKbModal = ref(false)
let pendingKbJump = null
const authMode = ref('login')
const authLoading = ref(false)
const authMessage = ref('')
const authError = ref(false)
const authForm = ref({ username: '', password: '', nickname: '' })
const taskStreams = createTaskStreams({
  onActiveChange: (tasks) => {
    activeTasks.value = tasks
  },
})
let messageTimer = null
let elapsedTimer = null
let focusBeforeAuth = null
let focusBeforeSidebar = null

// --- 状态展示 ---
const activeTaskByMedia = computed(() => {
  const tasks = new Map()
  for (const task of activeTasks.value) {
    const key = String(task.id)
    if (!tasks.has(key)) tasks.set(key, task)
  }
  return tasks
})

const systemStatusText = computed(() => {
  if (isOffline.value) return '网络已断开'
  if (uploading.value) {
    return uploadProgress.value.percent !== null
      ? `上传 ${uploadProgress.value.percent}%`
      : '处理中'
  }
  if (activeTasks.value.length) return `后台任务 ${activeTasks.value.length}`
  return '系统就绪'
})

const elapsedLabel = computed(() => {
  const total = elapsedSeconds.value
  if (total < 1) return ''
  const minutes = String(Math.floor(total / 60)).padStart(2, '0')
  return `${minutes}:${String(total % 60).padStart(2, '0')}`
})

const loadingHeadline = computed(() => {
  const fallback = sidebar.value.type === 'ai' ? 'Agent 正在分析视频证据' : '正在识别视频语音'
  const headline = sidebar.value.statusMessage || fallback
  // 用“已等待”而不是“已运行”：接管历史任务时计时是从打开面板算起的。
  return elapsedLabel.value ? `${headline} · 已等待 ${elapsedLabel.value}` : headline
})

const transcriptMeta = computed(() => {
  const length = sidebar.value.content?.length || 0
  if (!length) return ''
  return `共 ${length.toLocaleString('zh-CN')} 字`
})

const {
  videoUrl,
  uploading,
  uploadProgress,
  resumeHint,
  uploadAbort,
  startUpload,
  cancelUpload,
  resumeUpload,
  discardResumableUpload,
  handleUrlUpload,
  resetUpload,
} = useVideoUpload({
  currentUser,
  showMsg: (...args) => showMsg(...args),
  fetchList: (options) => fetchList(options),
  openAuthModal: () => openAuthModal(),
  openAgent: (media) => openAgent(media),
})

/** 成功提示自动消失；错误提示保留到用户点掉，避免关键失败原因 4 秒后就没了。 */
const showMsg = (msg, isError = false) => {
  clearTimeout(messageTimer)
  messageTimer = null
  message.value = msg
  messageIsError.value = isError
  if (isError) return
  messageTimer = setTimeout(() => {
    if (message.value !== msg) return
    message.value = ''
    messageIsError.value = false
  }, MESSAGE_TIMEOUT_MS)
}

const dismissMessage = () => {
  if (!messageIsError.value) return
  clearTimeout(messageTimer)
  messageTimer = null
  message.value = ''
  messageIsError.value = false
}

const hasMore = ref(false)
let searchTimer
watch(searchQuery, () => {
  clearTimeout(searchTimer)
  listRequestVersion++
  searchTimer = setTimeout(() => fetchList(), 250)
})
const fetchList = async ({ notify = false, more = false } = {}) => {
  const requestVersion = ++listRequestVersion
  const isCurrentSession = captureAuthSession()
  const isCurrentRequest = () => requestVersion === listRequestVersion && isCurrentSession()
  if (!currentUser.value) {
    list.value = []
    return list.value
  }
  listLoading.value = true
  listError.value = ''
  try {
    // 带时间戳绕开浏览器缓存，避免删除/新增之后列表还是旧的。
    const params = new URLSearchParams({ limit: '24', query: searchQuery.value.trim() })
    if (more && list.value.length) params.set('before', String(list.value.at(-1).id))
    const res = await apiRequest(`/media/list?${params}&_t=${Date.now()}`)
    if (res.status === 401) return null
    if (!res.ok) throw new Error('加载视频列表失败')
    const media = await res.json()
    if (!isCurrentRequest()) return null
    hasMore.value = media.length === 24
    list.value = more ? [...list.value, ...media] : media
  } catch (error) {
    if (!isCurrentRequest()) return null
    console.error(error)
    listError.value = '视频资料库加载失败，请稍后重试'
    if (notify) showMsg('视频资料库加载失败，请稍后刷新', true)
    return null
  } finally {
    if (isCurrentRequest()) listLoading.value = false
  }
  return list.value
}

const {
  sidebar,
  goalChips,
  analysisModes,
  traceStages,
  renderedMarkdown,
  transcribe,
  closeSidebar,
  openAgent,
  selectAnalysisMode,
  submitAgent,
  startNewAnalysis,
  startPlanEdit,
  cancelPlanEdit,
  addPlanTask,
  removePlanTask,
  browseHistory,
  rerunWithPlan,
  submitFollowUp,
  searchEvidence,
  sendFeedback,
  retryPlayback,
  handlePlaybackError,
  resetWorkspace,
  discardMediaWorkspace,
} = useAnalysisWorkspace({
  taskStreams,
  showMessage: showMsg,
  refreshMediaList: fetchList,
  findMediaItem: (id) => list.value.find((item) => item.id === id),
  onAnswerAppended: () => scrollToLatestAnswer(),
})

/** 追问的答案追加在长文末尾，主动滚过去，否则用户会以为“点了没反应”。 */
const scrollToLatestAnswer = async () => {
  await nextTick()
  const container = sidebarBody.value?.querySelector('.markdown-content')
  if (!container) return
  const headings = container.querySelectorAll('h2, h3')
  const anchor = headings.length ? headings[headings.length - 1] : container.lastElementChild
  anchor?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

let pendingSeek
const seekVideo = (seconds) => {
  pendingSeek?.abort()
  if (!Number.isFinite(seconds)) return
  const player = videoPlayer.value
  if (!player) {
    if (sidebar.value.playbackError) {
      showMsg('原视频加载失败，无法跳转，可先点“重新加载”', true)
    } else if (sidebar.value.playbackLoading) {
      showMsg('原视频还在载入，稍等一下再点这个时间戳')
    } else {
      showMsg('这个视频暂时没有可播放的原片，无法跳转', true)
    }
    return
  }
  if (player.readyState === 0) {
    pendingSeek = new AbortController()
    const mediaId = sidebar.value.mediaId
    player.addEventListener(
      'loadedmetadata',
      () => {
        if (player === videoPlayer.value && mediaId === sidebar.value.mediaId) seekVideo(seconds)
      },
      { once: true, signal: pendingSeek.signal },
    )
    return
  }
  const duration = player.duration
  const maxTime = Number.isFinite(duration) ? Math.max(0, duration - 0.1) : Number.MAX_SAFE_INTEGER
  player.currentTime = Math.min(Math.max(0, seconds), maxTime)
  player.play().catch(() => {})
  player.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
}

const seekEvidence = (event) => {
  const link = event.target.closest('a[href^="#video-t="]')
  if (!link) return
  event.preventDefault()
  seekVideo(Number(link.getAttribute('href').split('=')[1]))
}

const focusEvidence = async (hit) => {
  seekToEvidence(hit.startMs)
  if (hit.expanded || hit.fetching) return
  const id = sidebar.value.mediaId
  hit.fetching = true
  try {
    const response = await apiRequest(
      '/analysis/evidence-detail?' + new URLSearchParams({ id, startMs: hit.startMs }),
    )
    if (!response.ok) return
    const detail = await response.json()
    if (id === sidebar.value.mediaId && sidebar.value.evidenceResults.includes(hit))
      hit.expanded = [detail.transcript, ...(detail.ocrTexts || [])].filter(Boolean).join('\n')
  } catch {
    /* The original snippet remains available offline. */
  } finally {
    hit.fetching = false
  }
}
const jumpFromKnowledgeBase = async (hit) => {
  showKbModal.value = false
  const target = list.value.find((item) => item.id === hit.mediaId) || {
    id: hit.mediaId,
    filename: hit.filename,
  }
  pendingKbJump = { mediaId: hit.mediaId, seconds: Number(hit.startMs || 0) / 1000 }
  await openAgent(target)
  await nextTick()
  if (
    pendingKbJump &&
    sidebar.value.mediaId === pendingKbJump.mediaId &&
    sidebar.value.playbackUrl &&
    videoPlayer.value
  ) {
    const seconds = pendingKbJump.seconds
    pendingKbJump = null
    seekVideo(seconds)
  }
}

watch(
  () => sidebar.value.playbackUrl,
  async (url) => {
    if (!url || !pendingKbJump || sidebar.value.mediaId !== pendingKbJump.mediaId) return
    const seconds = pendingKbJump.seconds
    pendingKbJump = null
    await nextTick()
    seekVideo(seconds)
  },
)

const seekToEvidence = (timestampMs) => seekVideo(Number(timestampMs) / 1000)
const formatEvidenceTime = (timestampMs) => {
  const seconds = Math.max(0, Math.floor(Number(timestampMs) / 1000))
  const hours = Math.floor(seconds / 3600)
  const minutes = Math.floor((seconds % 3600) / 60)
  const time = `${String(minutes).padStart(2, '0')}:${String(seconds % 60).padStart(2, '0')}`
  return hours ? `${String(hours).padStart(2, '0')}:${time}` : time
}

/** Clipboard API 在非 HTTPS 环境不可用，这里保留一条降级路径，避免“复制失败”变成死路。 */
const copyToClipboard = async (text) => {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    // 继续走下面的降级方案。
  }
  try {
    const scratch = document.createElement('textarea')
    scratch.value = text
    scratch.setAttribute('readonly', '')
    scratch.style.position = 'fixed'
    scratch.style.top = '0'
    scratch.style.opacity = '0'
    document.body.appendChild(scratch)
    scratch.select()
    const copied = document.execCommand('copy')
    document.body.removeChild(scratch)
    return copied
  } catch {
    return false
  }
}

const copyResult = async () => {
  const content = sidebar.value.content
  if (!content) {
    showMsg('还没有可复制的内容', true)
    return
  }
  const label = sidebar.value.type === 'ai' ? '分析结果' : '转写全文'
  if (await copyToClipboard(content)) showMsg(`${label}已复制`)
  else showMsg('复制失败，请手动选中内容后复制', true)
}

const resultFileBaseName = () => {
  const title = sidebar.value.title || ''
  const raw = title.split(' · ').slice(1).join(' · ') || title
  const cleaned = raw
    .replace(/\.[^/.]+$/, '')
    .replace(/[\\/:*?"<>|]/g, '_')
    .trim()
  return cleaned || (sidebar.value.type === 'ai' ? 'analysis' : 'transcript')
}

const toggleHistory = (event) => {
  if (event.target.open) browseHistory()
  else sidebar.value.history = null
}

const downloadResult = () => exportDocument(sidebar.value.content)

const exportDocument = (content, suffix = '') => {
  if (!content) {
    showMsg('还没有可导出的内容', true)
    return
  }
  const isMarkdown = sidebar.value.type === 'ai'
  const blob = new Blob([content], {
    type: isMarkdown ? 'text/markdown;charset=utf-8' : 'text/plain;charset=utf-8',
  })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${resultFileBaseName()}${suffix}.${isMarkdown ? 'md' : 'txt'}`
  document.body.appendChild(link)
  link.click()
  document.body.removeChild(link)
  // 立刻 revoke 在部分浏览器会导致下载拿不到内容，延后一拍更稳。
  setTimeout(() => URL.revokeObjectURL(url), 0)
  showMsg(`已导出 ${link.download}`)
}

const deleteItem = async (item) => {
  if (deletingId.value) return
  const runningTask = activeTaskByMedia.value.get(String(item.id))
  const warning = runningTask
    ? '\n\n注意：该视频还有任务正在后台执行，删除后这次的结果会丢失。'
    : ''
  if (!confirm(`确认要永久删除 "${item.filename}" 吗？${warning}`)) return
  deletingId.value = item.id
  const isCurrentSession = captureAuthSession()
  try {
    const res = await apiRequest(`/media/delete?id=${item.id}`, { method: 'DELETE' })
    const text = await res.text()
    if (!isCurrentSession()) return
    if (res.ok) {
      listRequestVersion += 1
      listLoading.value = false
      showMsg(`已删除 ${item.filename}`)
      list.value = list.value.filter((i) => i.id !== item.id)
      discardMediaWorkspace(item.id)
    } else {
      showMsg('❌ ' + text, true)
    }
  } catch (e) {
    if (!isCurrentSession()) return
    showMsg('❌ 删除请求失败', true)
  } finally {
    if (isCurrentSession()) deletingId.value = null
  }
}

const { audioBytes, audioDownload, downloadAudio } = useAudioDownload(showMsg)
const restoreFocus = (element) => {
  if (element?.isConnected && typeof element.focus === 'function') element.focus()
}

const openAuthModal = () => {
  if (showAuthModal.value) return
  focusBeforeAuth = document.activeElement
  showAuthModal.value = true
  authMessage.value = ''
  authForm.value = { username: '', password: '', nickname: '' }
}
const closeAuthModal = () => {
  authRequestVersion += 1
  authLoading.value = false
  showAuthModal.value = false
  restoreFocus(focusBeforeAuth)
  focusBeforeAuth = null
}
const closeActiveOverlay = () => {
  if (showAuthModal.value) closeAuthModal()
  else if (showKbModal.value) showKbModal.value = false
  else if (sidebar.value.visible) closeSidebar()
}
const handleKeydown = (event) => {
  if (event.key === 'Escape') closeActiveOverlay()
}

/** 弹窗内循环 Tab，键盘用户不会一路跳到被遮住的背景里。 */
const trapPanelFocus = (event, panel) => {
  if (event.key !== 'Tab' || !panel) return
  const focusable = [
    ...panel.querySelectorAll(
      'button, input, textarea, select, a[href], summary, [tabindex]:not([tabindex="-1"])',
    ),
  ].filter((element) => !element.disabled && element.offsetParent !== null)
  if (!focusable.length) return
  const first = focusable[0]
  const last = focusable[focusable.length - 1]
  const active = document.activeElement
  if (event.shiftKey && (active === first || active === panel || !panel.contains(active))) {
    event.preventDefault()
    last.focus()
  } else if (!event.shiftKey && active === last) {
    event.preventDefault()
    first.focus()
  }
}

const switchAuthMode = ({ keepMessage = false } = {}) => {
  authMode.value = authMode.value === 'login' ? 'register' : 'login'
  if (!keepMessage) authMessage.value = ''
}
const handleAuth = async () => {
  if (authLoading.value) return
  if (!authForm.value.username || !authForm.value.password) {
    authMessage.value = '请输入完整的账号和密码'
    authError.value = true
    return
  }
  authLoading.value = true
  authMessage.value = ''
  const requestVersion = ++authRequestVersion
  const mode = authMode.value
  const endpoint = mode === 'login' ? '/user/login' : '/user/register'
  try {
    const res = await apiRequest(endpoint, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(authForm.value),
    })
    if (requestVersion !== authRequestVersion) return
    if (!res.ok) {
      const message = await res.text()
      if (requestVersion !== authRequestVersion) return
      authMessage.value = message || `请求失败（HTTP ${res.status}）`
      authError.value = true
      return
    }
    const data = await res.json().catch(() => null)
    if (requestVersion !== authRequestVersion) return
    if (!data?.userInfo) {
      authMessage.value = '服务端返回异常，请稍后重试'
      authError.value = true
      return
    }
    if (mode === 'login') {
      setAuthToken(data.token)
      currentUser.value = data.userInfo
      localStorage.setItem('user', JSON.stringify(data.userInfo))
      closeAuthModal()
      showMsg(`欢迎回来，${data.userInfo.nickname}`)
      fetchList({ notify: true })
    } else {
      authMessage.value = '注册成功，账号密码已保留，直接点“立即登录”即可'
      authError.value = false
      switchAuthMode({ keepMessage: true })
    }
  } catch (e) {
    if (requestVersion !== authRequestVersion) return
    console.error(e)
    authMessage.value = e?.message || '网络连接错误'
    authError.value = true
  } finally {
    if (requestVersion === authRequestVersion) authLoading.value = false
  }
}
/** 退出与登录失效走同一套清理，避免两处漏掉不同的字段。 */
const onExternalSession = (event) => {
  if (!['authToken', 'user', null].includes(event.key)) return
  resetSessionState(false)
  const saved = localStorage.getItem('user')
  if (saved && hasAuthToken()) {
    try {
      currentUser.value = JSON.parse(saved)
      closeAuthModal()
      void fetchList()
    } catch {}
  }
}
const resetSessionState = (removeUser = true) => {
  pendingSeek?.abort()
  audioDownload.value?.abort()
  resetUpload()
  listRequestVersion += 1
  authRequestVersion += 1
  authLoading.value = false
  deletingId.value = null
  listLoading.value = false
  listError.value = ''
  taskStreams.stopAll()
  resetWorkspace()
  currentUser.value = null
  showKbModal.value = false
  pendingKbJump = null
  list.value = []
  searchQuery.value = ''
  if (removeUser) localStorage.removeItem('user')
}

const logout = () => {
  if (hasAuthToken()) {
    apiRequest('/user/logout', { method: 'POST' }).catch(() => {})
  }
  resetSessionState()
  clearAuthToken()
  showMsg('已退出系统')
}

const handleAuthExpired = () => {
  resetSessionState()
  showMsg('登录状态已失效，请重新登录', true)
  openAuthModal()
}

const handleOnline = () => {
  isOffline.value = false
  showMsg('网络已恢复，正在同步最新状态')
  if (currentUser.value) fetchList()
}

const handleOffline = () => {
  isOffline.value = true
  showMsg('网络已断开：上传会自动重试，后台任务会在恢复后继续', true)
}

// 上传中误关标签页会白丢已传分片，这里让浏览器先问一句。
const handleBeforeUnload = (event) => {
  if (!uploading.value) return
  event.preventDefault()
  event.returnValue = ''
}

// 打开弹层时挂上标记类，锁背景滚动的规则只在窄屏生效（见样式里的说明）。
const overlayOpen = computed(
  () => sidebar.value.visible || showAuthModal.value || showKbModal.value,
)
watch(overlayOpen, (open) => {
  document.body.classList.toggle('overlay-open', open)
})

watch(
  () => sidebar.value.visible,
  async (visible) => {
    if (visible) {
      focusBeforeSidebar = document.activeElement
      await nextTick()
      sidebarPanel.value?.focus()
      return
    }
    restoreFocus(focusBeforeSidebar)
    focusBeforeSidebar = null
  },
)

// 长任务给一个时间锚点，用户才不会怀疑是不是卡死了。
watch(
  () => sidebar.value.loading,
  (loading) => {
    clearInterval(elapsedTimer)
    elapsedTimer = null
    elapsedSeconds.value = 0
    if (!loading) return
    const startedAt = Date.now()
    elapsedTimer = setInterval(() => {
      elapsedSeconds.value = Math.floor((Date.now() - startedAt) / 1000)
    }, 1000)
  },
)

onMounted(() => {
  applyTheme(theme.value)
  window.addEventListener('storage', onExternalSession)
  window.addEventListener('auth-expired', handleAuthExpired)
  window.addEventListener('keydown', handleKeydown)
  window.addEventListener('online', handleOnline)
  window.addEventListener('offline', handleOffline)
  window.addEventListener('beforeunload', handleBeforeUnload)
  const savedUser = localStorage.getItem('user')
  if (savedUser && hasAuthToken()) {
    try {
      currentUser.value = JSON.parse(savedUser)
    } catch (e) {}
  }
  fetchList({ notify: Boolean(currentUser.value) })
})
onUnmounted(() => {
  clearTimeout(searchTimer)
  audioDownload.value?.abort()
  pendingSeek?.abort()
  resetUpload()
  listRequestVersion += 1
  authRequestVersion += 1
  resetWorkspace()
  window.removeEventListener('storage', onExternalSession)
  window.removeEventListener('auth-expired', handleAuthExpired)
  window.removeEventListener('keydown', handleKeydown)
  window.removeEventListener('online', handleOnline)
  window.removeEventListener('offline', handleOffline)
  window.removeEventListener('beforeunload', handleBeforeUnload)
  clearTimeout(messageTimer)
  clearInterval(elapsedTimer)
  document.body.classList.remove('overlay-open')
  taskStreams.stopAll()
})
</script>

<style>
.app-stage {
  position: relative;
  z-index: 1;
  width: 100%;
  min-height: 100vh;
  color: var(--text-primary);
  font-family: var(--font-sans);
}

/* 柔和的氛围光与极细点阵背景 */
.ambient-grid {
  position: fixed;
  inset: 0;
  pointer-events: none;
  z-index: -3;
  background-image: radial-gradient(var(--border-subtle) 1px, transparent 1px);
  background-size: 28px 28px;
  mask-image: radial-gradient(ellipse 75% 55% at 50% 0%, #000 15%, transparent 80%);
  -webkit-mask-image: radial-gradient(ellipse 75% 55% at 50% 0%, #000 15%, transparent 80%);
}

.ambient-glow {
  position: fixed;
  pointer-events: none;
  z-index: -2;
  border-radius: 50%;
  filter: blur(90px);
}

.ambient-glow-left {
  top: -180px;
  left: 50%;
  transform: translateX(-65%);
  width: min(760px, 85vw);
  height: 440px;
  background: radial-gradient(circle, rgba(99, 102, 241, 0.2) 0%, transparent 70%);
}

.ambient-glow-right {
  top: -120px;
  left: 50%;
  transform: translateX(5%);
  width: min(620px, 75vw);
  height: 360px;
  background: radial-gradient(circle, rgba(56, 189, 248, 0.14) 0%, transparent 72%);
}

[data-theme='light'] .ambient-glow-left {
  background: radial-gradient(circle, rgba(79, 70, 229, 0.11) 0%, transparent 70%);
}

[data-theme='light'] .ambient-glow-right {
  background: radial-gradient(circle, rgba(2, 132, 199, 0.09) 0%, transparent 72%);
}

/* 顶部玻璃导航栏 */
.navbar {
  position: sticky;
  top: 0;
  z-index: 100;
  width: 100%;
  background: var(--bg-glass);
  backdrop-filter: blur(18px);
  -webkit-backdrop-filter: blur(18px);
  border-bottom: 1px solid var(--border-subtle);
}

.nav-content {
  max-width: 1240px;
  height: 64px;
  margin: 0 auto;
  padding: 0 28px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
}

.brand {
  display: flex;
  align-items: center;
  gap: 10px;
}

.brand-mark {
  width: 34px;
  height: 34px;
  border-radius: 10px;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 6px 18px -4px rgba(99, 102, 241, 0.5);
}

.brand-name {
  font-size: 1.18rem;
  font-weight: 700;
  letter-spacing: -0.025em;
  color: var(--text-primary);
}

.beta-badge {
  font-family: var(--font-mono);
  font-size: 0.65rem;
  font-weight: 600;
  letter-spacing: 0.08em;
  padding: 2px 7px;
  border-radius: 999px;
  color: var(--accent-hover);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
}

.nav-controls {
  display: flex;
  align-items: center;
  gap: 10px;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 6px 12px;
  border-radius: 999px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  font-size: 0.78rem;
  color: var(--text-secondary);
}

.status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--success);
  box-shadow: 0 0 8px var(--success);
}

.status-pill.is-active .status-dot {
  background: var(--accent);
  box-shadow: 0 0 10px var(--accent);
  animation: pulse-dot 1.4s ease-in-out infinite;
}

.status-pill.is-offline .status-dot {
  background: var(--danger);
  box-shadow: 0 0 8px var(--danger);
}

.theme-btn {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: all 0.2s ease;
}

.theme-btn:hover {
  color: var(--text-primary);
  border-color: var(--border-strong);
  background: var(--bg-surface-2);
}

.auth-btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 8px 15px;
  border-radius: 10px;
  border: none;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.84rem;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 6px 18px -4px rgba(99, 102, 241, 0.45);
  transition: all 0.2s ease;
}

.auth-btn:hover {
  background: var(--accent-gradient-hover);
  transform: translateY(-1px);
}

.user-profile {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 6px 4px 5px;
  border-radius: 999px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
}

.user-avatar {
  width: 26px;
  height: 26px;
  border-radius: 50%;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.76rem;
  font-weight: 700;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.user-name {
  font-size: 0.84rem;
  font-weight: 500;
  color: var(--text-primary);
  max-width: 120px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.logout-btn {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  border: none;
  background: transparent;
  color: var(--text-muted);
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: all 0.2s ease;
}

.logout-btn:hover {
  color: var(--danger);
  background: var(--danger-soft);
}

/* 主容器与左右非对称 Studio Hero */
.main-container {
  max-width: 1240px;
  margin: 0 auto;
  padding: 36px 28px 80px;
}

.studio-hero {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1.08fr);
  align-items: center;
  gap: 44px;
  margin-bottom: 36px;
  animation: fadeUp 0.5s cubic-bezier(0.16, 1, 0.3, 1) both;
}

.hero-editorial {
  text-align: left;
}

.hero-eyebrow {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 5px 12px;
  border-radius: 999px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  box-shadow: var(--shadow-sm);
  font-family: var(--font-mono);
  font-size: 0.7rem;
  letter-spacing: 0.06em;
  color: var(--text-secondary);
  margin-bottom: 18px;
}

.eyebrow-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent-cyan);
  box-shadow: 0 0 8px var(--accent-cyan);
}

.slogan-main {
  font-size: clamp(2rem, 3.6vw, 3.05rem);
  font-weight: 700;
  letter-spacing: -0.035em;
  line-height: 1.16;
  color: var(--text-primary);
  margin-bottom: 16px;
}

.slogan-highlight {
  background: var(--accent-gradient);
  -webkit-background-clip: text;
  background-clip: text;
  color: transparent;
}

.slogan-sub {
  font-size: 0.94rem;
  line-height: 1.72;
  color: var(--text-secondary);
  margin-bottom: 24px;
  max-width: 480px;
}

.hero-metrics {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.metric-tile {
  padding: 12px 14px;
  border-radius: 12px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  box-shadow: var(--shadow-sm);
  text-align: left;
  transition: all 0.2s ease;
}

.metric-tile strong {
  display: block;
  font-family: var(--font-mono);
  font-size: 1rem;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 3px;
}

.metric-tile span {
  display: block;
  font-size: 0.74rem;
  color: var(--text-muted);
}

.metric-tile.interactive {
  cursor: pointer;
  border-color: var(--accent-border);
  background: var(--accent-soft);
}

.metric-tile.interactive strong {
  color: var(--accent-hover);
}

.metric-tile.interactive:hover {
  transform: translateY(-2px);
  box-shadow: var(--shadow-glow);
}

.hero-cta-row {
  display: flex;
  align-items: center;
  gap: 14px;
  margin-top: 22px;
}

.hero-primary-cta {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  border: none;
  border-radius: 11px;
  padding: 11px 20px;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.88rem;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 8px 22px -6px rgba(99, 102, 241, 0.5);
  transition: all 0.2s ease;
}

.hero-primary-cta:hover {
  background: var(--accent-gradient-hover);
  transform: translateY(-1px);
}

.hero-demo-link {
  font-size: 0.86rem;
  font-weight: 500;
  color: var(--text-secondary);
  text-decoration: none;
  padding: 9px 14px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  transition: all 0.2s ease;
}

.hero-demo-link:hover {
  color: var(--text-primary);
  border-color: var(--border-strong);
}

/* 顶部悬浮 Toast（不挤压页面布局） */
.notification-bar {
  position: fixed;
  top: 76px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 1500;
  max-width: min(560px, calc(100vw - 32px));
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 10px 20px;
  border-radius: 999px;
  background: var(--bg-surface);
  border: 1px solid var(--accent-border);
  box-shadow: var(--shadow-lg);
  color: var(--text-primary);
  font-size: 0.86rem;
  font-weight: 500;
}

.notification-bar.error {
  background: var(--bg-surface);
  border-color: var(--danger-border);
  color: var(--danger);
  cursor: pointer;
}

.toast-pop-enter-active,
.toast-pop-leave-active {
  transition: all 0.24s ease;
}

.toast-pop-enter-from,
.toast-pop-leave-to {
  opacity: 0;
  transform: translate(-50%, -10px);
}

/* 跨视频 RAG 聚光灯横幅 */
.rag-spotlight {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  padding: 18px 22px;
  margin-bottom: 28px;
  border-radius: 16px;
  background:
    linear-gradient(120deg, var(--accent-soft) 0%, rgba(56, 189, 248, 0.06) 100%), var(--bg-surface);
  border: 1px solid var(--accent-border);
  box-shadow: var(--shadow-sm), var(--inner-highlight);
  animation: fadeUp 0.55s 0.05s cubic-bezier(0.16, 1, 0.3, 1) both;
}

.rag-spotlight-left {
  display: flex;
  align-items: center;
  gap: 14px;
  min-width: 0;
}

.rag-icon-badge {
  flex-shrink: 0;
  width: 42px;
  height: 42px;
  border-radius: 12px;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 8px 20px -6px rgba(99, 102, 241, 0.55);
}

.rag-copy {
  min-width: 0;
}

.rag-title-line {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 3px;
}

.rag-title-line strong {
  font-size: 0.98rem;
  font-weight: 650;
  color: var(--text-primary);
}

.rag-pill {
  font-family: var(--font-mono);
  font-size: 0.66rem;
  font-weight: 600;
  letter-spacing: 0.06em;
  padding: 2px 8px;
  border-radius: 999px;
  color: var(--accent-hover);
  background: var(--bg-surface);
  border: 1px solid var(--accent-border);
}

.rag-copy p {
  font-size: 0.83rem;
  color: var(--text-secondary);
  line-height: 1.5;
}

/* 未登录 Bento 能力展板 */
.bento-showcase {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px;
  margin-top: 8px;
  animation: fadeUp 0.6s 0.1s cubic-bezier(0.16, 1, 0.3, 1) both;
}

.bento-card {
  padding: 22px;
  border-radius: 16px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  box-shadow: var(--shadow-sm), var(--inner-highlight);
  display: flex;
  flex-direction: column;
  gap: 10px;
  transition:
    border-color 0.2s ease,
    transform 0.2s ease;
}

.bento-card:hover {
  border-color: var(--accent-border);
  transform: translateY(-2px);
}

.bento-index {
  font-family: var(--font-mono);
  font-size: 0.7rem;
  font-weight: 600;
  letter-spacing: 0.08em;
  color: var(--accent-hover);
}

.bento-card h4 {
  font-size: 1.02rem;
  font-weight: 650;
  color: var(--text-primary);
  letter-spacing: -0.015em;
}

.bento-card p {
  font-size: 0.84rem;
  line-height: 1.65;
  color: var(--text-secondary);
  flex: 1;
}

.bento-preview {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  padding: 9px 11px;
  border-radius: 10px;
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  font-size: 0.76rem;
  color: var(--text-secondary);
  overflow: hidden;
}

.mini-pill {
  flex-shrink: 0;
  font-family: var(--font-mono);
  font-size: 0.7rem;
  font-weight: 600;
  padding: 2px 7px;
  border-radius: 6px;
  color: var(--accent-hover);
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
}

.mini-pill.ok {
  color: var(--success);
  background: var(--success-soft);
  border-color: var(--success-border);
}

.mini-pill.cyan {
  color: var(--accent-cyan);
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.32);
}

.mini-line {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.floating-action-row,
.load-more-row {
  display: flex;
  justify-content: center;
  margin: 22px 0;
}

.secondary-btn {
  padding: 10px 22px;
  border-radius: 10px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-primary);
  font-size: 0.86rem;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.2s ease;
}

.secondary-btn:hover:not(:disabled) {
  border-color: var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent-hover);
}

.secondary-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.primary-btn {
  width: 100%;
  border: none;
  border-radius: 10px;
  padding: 12px 18px;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.92rem;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 8px 22px -6px rgba(99, 102, 241, 0.5);
  transition: all 0.2s ease;
}

.primary-btn:hover:not(:disabled) {
  background: var(--accent-gradient-hover);
  transform: translateY(-1px);
}

.primary-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
  transform: none;
  box-shadow: none;
}

.quantum-loader {
  width: 40px;
  height: 40px;
  border: 2.5px solid var(--border-default);
  border-top-color: var(--accent);
  border-right-color: var(--accent-cyan);
  border-radius: 50%;
  animation: spin 0.8s linear infinite;
}

.quantum-loader.small {
  width: 30px;
  height: 30px;
  margin: 0 auto;
}

/* 视频资料库 */
.workspace-section {
  animation: fadeUp 0.6s 0.08s cubic-bezier(0.16, 1, 0.3, 1) both;
}

.section-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 16px;
  margin-bottom: 24px;
  padding-bottom: 16px;
  border-bottom: 1px solid var(--border-subtle);
}

.library-title {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}

.section-header h3 {
  font-size: 1.25rem;
  font-weight: 650;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.count-chip {
  font-family: var(--font-mono);
  font-size: 0.74rem;
  color: var(--text-secondary);
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  padding: 3px 10px;
  border-radius: 999px;
}

.kb-trigger-btn {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 10px 18px;
  border-radius: 11px;
  border: none;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.84rem;
  font-weight: 600;
  cursor: pointer;
  white-space: nowrap;
  box-shadow: 0 8px 20px -6px rgba(99, 102, 241, 0.5);
  transition: all 0.2s ease;
}

.kb-trigger-btn:hover {
  background: var(--accent-gradient-hover);
  transform: translateY(-1px);
}

.status-filter-group {
  display: inline-flex;
  padding: 3px;
  border-radius: 10px;
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  gap: 2px;
}

.status-filter-group button {
  border: none;
  background: transparent;
  color: var(--text-secondary);
  padding: 5px 11px;
  border-radius: 7px;
  font-size: 0.78rem;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.16s ease;
}

.status-filter-group button:hover {
  color: var(--text-primary);
}

.status-filter-group button.active {
  background: var(--bg-surface);
  color: var(--text-primary);
  font-weight: 600;
  box-shadow: var(--shadow-sm);
}

.library-tools {
  display: flex;
  align-items: center;
  gap: 10px;
}

.view-toggle {
  display: inline-flex;
  padding: 3px;
  border-radius: 10px;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  gap: 2px;
}

.view-toggle button {
  width: 32px;
  height: 32px;
  border: none;
  border-radius: 7px;
  background: transparent;
  color: var(--text-muted);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: all 0.16s ease;
}

.view-toggle button:hover {
  color: var(--text-primary);
}

.view-toggle button.active {
  background: var(--accent-soft);
  color: var(--accent-hover);
}

.library-search {
  width: min(260px, 100%);
  display: flex;
  align-items: center;
  gap: 9px;
  padding: 8px 13px;
  border-radius: 10px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-muted);
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}

.library-search:focus-within {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
  color: var(--accent-hover);
}

.library-search input {
  width: 100%;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--text-primary);
  font-size: 0.88rem;
}

.library-search input::placeholder {
  color: var(--text-muted);
}

.card-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(340px, 1fr));
  gap: 18px;
}

.card-grid.is-list {
  grid-template-columns: 1fr;
  gap: 12px;
}

.card-grid.is-list .project-card {
  flex-direction: row;
  align-items: center;
}

.card-grid.is-list .card-meta {
  flex: 1;
  min-width: 0;
  padding: 15px 18px;
}

.card-grid.is-list .action-dock {
  flex-shrink: 0;
  border-top: none;
  border-left: 1px solid var(--border-subtle);
  background: transparent;
  padding: 12px 48px 12px 16px;
}

.card-grid.is-list .delete-btn {
  top: 50%;
  transform: translateY(-50%);
}

.library-empty {
  padding: 56px 24px;
  text-align: center;
  color: var(--text-secondary);
  background: var(--bg-surface);
  border: 1px dashed var(--border-default);
  border-radius: var(--radius-lg);
  font-size: 0.92rem;
}

.library-empty button {
  margin-top: 14px;
  padding: 7px 16px;
  border-radius: 8px;
  border: 1px solid var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent-hover);
  font-size: 0.84rem;
  font-weight: 500;
  cursor: pointer;
}

/* 右侧工作区抽屉 */
.sidebar-backdrop {
  position: fixed;
  inset: 0;
  background: var(--bg-backdrop);
  backdrop-filter: blur(8px);
  z-index: 998;
}

.sidebar-panel {
  position: fixed;
  top: 0;
  right: -960px;
  width: 920px;
  max-width: calc(100vw - 24px);
  height: 100%;
  background: var(--bg-surface);
  border-left: 1px solid var(--border-default);
  z-index: 999;
  transition: right 0.36s cubic-bezier(0.16, 1, 0.3, 1);
  display: flex;
  flex-direction: column;
  box-shadow: var(--shadow-lg);
  outline: none;
}

.sidebar-panel.is-open {
  right: 0;
}

.sidebar-header {
  padding: 16px 28px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  background: var(--bg-surface-2);
}

.sidebar-title {
  font-size: 1.05rem;
  font-weight: 600;
  color: var(--text-primary);
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.icon {
  flex-shrink: 0;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  background: var(--accent-soft);
  border: 1px solid var(--accent-border);
  color: var(--accent-hover);
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.close-btn {
  flex-shrink: 0;
  width: 34px;
  height: 34px;
  border-radius: 9px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-secondary);
  display: inline-flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: all 0.2s ease;
}

.close-btn:hover {
  color: var(--text-primary);
  border-color: var(--border-strong);
  background: var(--bg-surface-3);
}

.sidebar-body {
  flex: 1;
  overflow-y: auto;
  padding: 26px 32px 44px;
}

/* 视频播放器区 */
.video-evidence {
  margin-bottom: 24px;
  background: #050609;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-lg);
  overflow: hidden;
  box-shadow: var(--shadow-sm);
}

.video-evidence video {
  display: block;
  width: 100%;
  max-height: 410px;
  aspect-ratio: 16 / 9;
  background: #000;
  object-fit: contain;
}

.video-evidence p,
.video-evidence-loading {
  padding: 10px 16px;
  color: var(--text-secondary);
  background: var(--bg-surface-2);
  border-top: 1px solid var(--border-subtle);
  font-size: 0.8rem;
}

.video-evidence-loading {
  min-height: 110px;
  display: grid;
  place-items: center;
  border-top: 0;
}

.video-evidence-error {
  min-height: 110px;
  padding: 18px 20px;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  background: var(--bg-surface-2);
  color: var(--danger);
  font-size: 0.86rem;
}

.video-evidence-error button {
  border: 1px solid var(--danger-border);
  background: var(--danger-soft);
  color: var(--danger);
  padding: 6px 12px;
  border-radius: 8px;
  font-size: 0.8rem;
  cursor: pointer;
}

/* 分析目标编排区 */
.agent-composer {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.agent-caption {
  color: var(--text-secondary);
  font-size: 0.84rem;
  font-weight: 500;
}

.inline-error {
  padding: 11px 14px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--danger-border);
  background: var(--danger-soft);
  color: var(--danger);
  font-size: 0.86rem;
  line-height: 1.55;
}

.agent-composer textarea,
.follow-up-box textarea {
  width: 100%;
  min-height: 96px;
  resize: vertical;
  background: var(--bg-input);
  color: var(--text-primary);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-md);
  padding: 13px 15px;
  font-size: 0.92rem;
  line-height: 1.65;
  outline: none;
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}

.agent-composer textarea:focus,
.follow-up-box textarea:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.field-counter {
  color: var(--text-muted);
  font-family: var(--font-mono);
  font-size: 0.74rem;
  text-align: right;
}

/* 顶部二选一分段开关 */
.mode-segmented {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
  padding: 5px;
  border-radius: var(--radius-md);
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
}

.mode-segment {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 3px;
  padding: 10px 14px;
  text-align: left;
  border: 1px solid transparent;
  border-radius: calc(var(--radius-md) - 3px);
  background: transparent;
  color: var(--text-secondary);
  cursor: pointer;
  transition:
    background-color 0.18s ease,
    border-color 0.18s ease,
    box-shadow 0.18s ease,
    color 0.18s ease;
}

.mode-segment strong {
  font-size: 0.9rem;
  font-weight: 600;
  color: var(--text-primary);
}

.mode-segment span {
  font-size: 0.74rem;
  line-height: 1.35;
  color: var(--text-muted);
}

.mode-segment:hover:not(.active) {
  background: var(--bg-surface-3);
}

.mode-segment.active {
  background: var(--bg-surface);
  border-color: var(--accent-border);
  box-shadow: var(--shadow-sm);
}

.mode-segment.active strong {
  color: var(--accent-hover);
}

.mode-segment.active span {
  color: var(--text-secondary);
}

/* 单行动态快捷胶囊（点击仅填词，无选中态冲突） */
.goal-chips {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.goal-chips-label {
  flex-shrink: 0;
  font-size: 0.76rem;
  font-weight: 500;
  color: var(--text-muted);
}

.goal-chips-list {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
}

.goal-chip {
  padding: 5px 12px;
  border-radius: 999px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface-2);
  color: var(--text-secondary);
  font-size: 0.78rem;
  font-weight: 500;
  line-height: 1.35;
  cursor: pointer;
  transition:
    border-color 0.16s ease,
    background-color 0.16s ease,
    color 0.16s ease,
    transform 0.16s ease;
}

.goal-chip:hover {
  border-color: var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent-hover);
  transform: translateY(-1px);
}

.goal-chip:active {
  transform: translateY(0);
}

.agent-run-btn {
  border: none;
  border-radius: 12px;
  padding: 13px 20px;
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-size: 0.94rem;
  font-weight: 600;
  cursor: pointer;
  box-shadow: 0 8px 24px -6px rgba(99, 102, 241, 0.5);
  transition: all 0.2s ease;
}

.agent-run-btn:hover:not(:disabled) {
  background: var(--accent-gradient-hover);
  transform: translateY(-1px);
}

.agent-run-btn:disabled,
.follow-up-box button:disabled {
  opacity: 0.45;
  cursor: not-allowed;
  transform: none;
  box-shadow: none;
}

/* 运行中状态 */
.agent-running {
  display: flex;
  flex-direction: column;
  gap: 20px;
}

.loading-state {
  min-height: 220px;
  padding: 28px 20px;
  border-radius: var(--radius-lg);
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  color: var(--text-primary);
  gap: 14px;
}

.loading-state p {
  max-width: 34rem;
  text-align: center;
  font-size: 0.92rem;
}

.stream-offline {
  color: var(--danger);
  font-family: var(--font-mono);
  font-size: 0.8rem;
}

.loading-hint {
  color: var(--text-muted);
  font-size: 0.8rem;
}

/* 结果操作条与视频内证据检索 */
.result-actions {
  display: flex;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  margin-bottom: 16px;
}

.result-actions button {
  border: 1px solid var(--border-subtle);
  border-radius: 9px;
  background: var(--bg-surface-2);
  color: var(--text-secondary);
  padding: 7px 13px;
  font-size: 0.82rem;
  font-weight: 500;
  cursor: pointer;
  transition: all 0.18s ease;
}

.result-actions button:hover:not(:disabled) {
  border-color: var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent-hover);
}

.result-actions button:disabled {
  opacity: 0.4;
  cursor: not-allowed;
}

.evidence-search {
  margin: 14px 0 24px;
}

.evidence-search-form {
  display: grid;
  grid-template-columns: minmax(0, 1fr) auto;
  gap: 8px;
}

.evidence-search-form input {
  min-width: 0;
  border: 1px solid var(--border-default);
  border-radius: 10px;
  background: var(--bg-input);
  color: var(--text-primary);
  padding: 10px 14px;
  font-size: 0.88rem;
  outline: none;
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}

.evidence-search-form input:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.evidence-search-form button {
  border: 1px solid var(--accent-border);
  border-radius: 10px;
  background: var(--accent-soft);
  color: var(--accent-hover);
  padding: 10px 16px;
  font-size: 0.84rem;
  font-weight: 600;
  cursor: pointer;
  transition: all 0.18s ease;
}

.evidence-search-form button:hover:not(:disabled) {
  background: var(--accent);
  color: var(--text-on-accent);
}

.evidence-search-form button:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.evidence-search-error {
  margin-top: 8px;
  color: var(--danger);
  font-size: 0.82rem;
}

.evidence-search-results {
  display: grid;
  gap: 8px;
  margin-top: 10px;
}

.evidence-search-results button {
  display: grid;
  grid-template-columns: 58px 72px minmax(0, 1fr);
  gap: 10px;
  align-items: center;
  text-align: left;
  border: 1px solid var(--border-subtle);
  border-radius: 10px;
  background: var(--bg-surface-2);
  color: var(--text-body);
  padding: 10px 12px;
  font-size: 0.84rem;
  cursor: pointer;
  transition: all 0.18s ease;
}

.evidence-search-results button:hover {
  border-color: var(--accent-border);
  background: var(--accent-soft);
}

.evidence-search-results strong {
  font-family: var(--font-mono);
  font-size: 0.78rem;
  color: var(--accent-hover);
}

.evidence-search-results small {
  font-family: var(--font-mono);
  font-size: 0.72rem;
  color: var(--accent-cyan);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.evidence-search-results span {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.evidence-search-results span.evidence-full {
  grid-column: 1 / -1;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  max-height: 12rem;
  overflow: auto;
  padding-top: 8px;
  border-top: 1px solid var(--border-subtle);
  color: var(--text-secondary);
  line-height: 1.6;
}

/* 长文图文精讲学习笔记排版 */
.markdown-content,
.text-content {
  line-height: 1.82;
  color: var(--text-body);
  font-size: 0.96rem;
}

.text-meta {
  margin-bottom: 10px;
  color: var(--text-muted);
  font-family: var(--font-mono);
  font-size: 0.78rem;
}

.text-content pre {
  white-space: pre-wrap;
  font-family: var(--font-mono);
  font-size: 0.86rem;
  line-height: 1.7;
  background: var(--bg-input);
  padding: 18px;
  border-radius: var(--radius-md);
  border: 1px solid var(--border-subtle);
  color: var(--text-body);
}

.markdown-content h1,
.markdown-content h2,
.markdown-content h3 {
  color: var(--text-primary);
  font-weight: 650;
  letter-spacing: -0.02em;
  line-height: 1.38;
}

.markdown-content h1 {
  font-size: 1.48rem;
  margin-top: 0.4em;
  margin-bottom: 0.8em;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--border-subtle);
}

.markdown-content h2 {
  font-size: 1.22rem;
  margin-top: 1.8em;
  margin-bottom: 0.75em;
  padding-left: 12px;
  border-left: 3px solid var(--accent);
}

.markdown-content h3 {
  font-size: 1.04rem;
  margin-top: 1.4em;
  margin-bottom: 0.55em;
}

.markdown-content p {
  margin-bottom: 1.05em;
}

.markdown-content ul,
.markdown-content ol {
  padding-left: 22px;
  margin-bottom: 1.1em;
}

.markdown-content li {
  margin-bottom: 8px;
}

.markdown-content li::marker {
  color: var(--accent-hover);
}

.markdown-content strong {
  color: var(--text-primary);
  font-weight: 650;
}

.markdown-content blockquote {
  margin: 1.2rem 0;
  padding: 12px 16px;
  border-left: 3px solid var(--accent);
  background: var(--accent-soft);
  color: var(--text-body);
  border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
}

.markdown-content blockquote p:last-child {
  margin-bottom: 0;
}

.markdown-content code {
  font-family: var(--font-mono);
  background: var(--bg-surface-2);
  border: 1px solid var(--border-subtle);
  padding: 2px 6px;
  border-radius: 6px;
  font-size: 0.85em;
  color: var(--text-primary);
}

.markdown-content pre {
  background: var(--bg-input);
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  padding: 16px 18px;
  overflow-x: auto;
  margin: 1.15rem 0;
}

.markdown-content pre code {
  background: transparent;
  border: none;
  padding: 0;
  font-size: 0.86rem;
  line-height: 1.65;
}

.markdown-content table {
  width: 100%;
  border-collapse: separate;
  border-spacing: 0;
  margin: 1.2rem 0;
  font-size: 0.89rem;
  display: block;
  overflow-x: auto;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
}

.markdown-content th,
.markdown-content td {
  border-bottom: 1px solid var(--border-subtle);
  border-right: 1px solid var(--border-subtle);
  padding: 10px 14px;
  text-align: left;
  vertical-align: top;
}

.markdown-content th:last-child,
.markdown-content td:last-child {
  border-right: none;
}

.markdown-content tbody tr:last-child td {
  border-bottom: none;
}

.markdown-content th {
  background: var(--bg-surface-2);
  color: var(--text-primary);
  font-weight: 600;
}

.markdown-content tbody tr:nth-child(even) {
  background: var(--bg-surface-2);
}

.markdown-content .katex-display {
  overflow-x: auto;
  overflow-y: hidden;
  padding: 10px 6px;
  margin: 1rem 0;
}

.markdown-content a[href^='#video-t='] {
  display: inline-flex;
  align-items: center;
  padding: 1px 8px;
  border-radius: 6px;
  border: 1px solid var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent-hover);
  text-decoration: none;
  font-family: var(--font-mono);
  font-size: 0.82em;
  font-weight: 500;
  transition: all 0.16s ease;
}

.markdown-content a[href^='#video-t=']:hover {
  background: var(--accent);
  border-color: var(--accent);
  color: var(--text-on-accent);
}

.markdown-content a.video-frame-card {
  display: block;
  padding: 0;
  margin: 1.25rem 0;
  border: 1px solid var(--border-default);
  border-radius: var(--radius-md);
  overflow: hidden;
  background: var(--bg-surface-2);
  font-family: inherit;
  box-shadow: var(--shadow-sm);
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease,
    transform 0.2s ease;
}

.markdown-content a.video-frame-card:hover {
  background: var(--bg-surface-2);
  border-color: var(--accent-border);
  box-shadow: var(--shadow-glow);
  transform: translateY(-2px);
}

.markdown-content a.video-frame-card img {
  display: block;
  width: 100%;
  max-height: 360px;
  object-fit: contain;
  background: #050609;
}

.markdown-content .video-frame-caption {
  display: block;
  padding: 10px 14px;
  font-size: 0.82rem;
  font-weight: 500;
  color: var(--accent-hover);
  border-top: 1px solid var(--border-subtle);
  background: var(--bg-surface-2);
}

.markdown-content details {
  margin-top: 1.5rem;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  padding: 12px 16px;
  background: var(--bg-surface-2);
}

.markdown-content summary {
  cursor: pointer;
  color: var(--text-secondary);
  font-size: 0.86rem;
  font-weight: 600;
  user-select: none;
}

.markdown-content summary:hover {
  color: var(--accent-hover);
}

.markdown-content details[open] summary {
  margin-bottom: 12px;
  padding-bottom: 10px;
  border-bottom: 1px solid var(--border-subtle);
}

/* 分析详情 / 诊断面板 */
.agent-inspector {
  margin-top: 28px;
  border: 1px solid var(--border-subtle);
  border-radius: var(--radius-md);
  background: var(--bg-surface-2);
  padding: 12px 16px;
}

.agent-inspector summary {
  color: var(--text-secondary);
  cursor: pointer;
  font-size: 0.88rem;
  font-weight: 600;
  user-select: none;
}

.agent-inspector summary:hover {
  color: var(--text-primary);
}

.document-history summary {
  cursor: pointer;
}
.document-history .plan-edit-trigger {
  display: block;
  max-width: 100%;
  white-space: normal;
  text-align: left;
}
.document-history .plan-edit-trigger[aria-pressed='true'] {
  text-decoration: underline;
}

.agent-inspector-content {
  margin-top: 14px;
  padding-top: 14px;
  border-top: 1px solid var(--border-subtle);
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.agent-meta-block {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.meta-label {
  font-size: 0.78rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: var(--text-muted);
}

.agent-meta-block ol {
  padding-left: 20px;
  color: var(--text-body);
  font-size: 0.88rem;
  line-height: 1.7;
}

.plan-edit-trigger,
.plan-editor button {
  align-self: flex-start;
  padding: 6px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-default);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 0.8rem;
  cursor: pointer;
  transition: all 0.18s ease;
}

.plan-edit-trigger:hover,
.plan-editor button:hover:not(:disabled) {
  border-color: var(--accent-border);
  color: var(--accent-hover);
  background: var(--accent-soft);
}

.plan-editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.plan-editor-row {
  display: flex;
  gap: 8px;
}

.plan-editor-row input {
  flex: 1;
  padding: 8px 12px;
  border-radius: 8px;
  border: 1px solid var(--border-default);
  background: var(--bg-input);
  color: var(--text-primary);
  font-size: 0.86rem;
}

.plan-editor-actions {
  display: flex;
  gap: 8px;
  margin-top: 4px;
}

.stage-list,
.quality-row {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.stage-chip,
.quality-chip {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 4px 10px;
  border-radius: 999px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  font-size: 0.76rem;
  color: var(--text-secondary);
}

.stage-dur {
  font-family: var(--font-mono);
  color: var(--accent-hover);
}

.quality-chip.ok {
  color: var(--success);
  background: var(--success-soft);
  border-color: var(--success-border);
}

.quality-chip.warn {
  color: var(--warning);
  background: var(--warning-soft);
  border-color: rgba(251, 191, 36, 0.32);
}

.quality-chip.danger {
  color: var(--danger);
  background: var(--danger-soft);
  border-color: var(--danger-border);
}

/* 追问与反馈 */
.follow-up-box {
  display: grid;
  grid-template-columns: 1fr auto;
  gap: 10px;
  margin-top: 26px;
}

.follow-up-box textarea {
  min-height: 76px;
}

.follow-up-box button {
  align-self: stretch;
  min-width: 84px;
  border: none;
  border-radius: var(--radius-md);
  background: var(--accent-gradient);
  color: var(--text-on-accent);
  font-weight: 600;
  font-size: 0.88rem;
  cursor: pointer;
  transition: all 0.2s ease;
}

.follow-up-box button:hover:not(:disabled) {
  background: var(--accent-gradient-hover);
}

.feedback-row {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 18px;
  color: var(--text-muted);
  font-size: 0.84rem;
}

.feedback-row button {
  border: 1px solid var(--border-subtle);
  border-radius: 8px;
  background: var(--bg-surface-2);
  color: var(--text-secondary);
  padding: 5px 12px;
  font-size: 0.8rem;
  cursor: pointer;
  transition: all 0.18s ease;
}

.feedback-row button:hover,
.feedback-row button.active {
  border-color: var(--accent-border);
  background: var(--accent-soft);
  color: var(--accent-hover);
}

/* 登录弹窗 */
.auth-backdrop {
  position: fixed;
  inset: 0;
  background: var(--bg-backdrop);
  backdrop-filter: blur(10px);
  z-index: 2000;
  display: flex;
  justify-content: center;
  align-items: center;
  padding: 20px;
}

.auth-panel {
  width: 410px;
  max-width: 94vw;
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  border-radius: var(--radius-xl);
  box-shadow: var(--shadow-lg), var(--inner-highlight);
  overflow: hidden;
  animation: fadeUp 0.24s cubic-bezier(0.16, 1, 0.3, 1);
}

.auth-header {
  padding: 22px 24px 18px;
  border-bottom: 1px solid var(--border-subtle);
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  background: var(--bg-surface-2);
}

.auth-kicker {
  display: block;
  font-family: var(--font-mono);
  font-size: 0.7rem;
  text-transform: uppercase;
  letter-spacing: 0.08em;
  color: var(--accent-hover);
  margin-bottom: 4px;
}

.auth-title {
  font-size: 1.24rem;
  font-weight: 700;
  color: var(--text-primary);
  letter-spacing: -0.02em;
}

.auth-body {
  padding: 24px;
}

.input-group {
  margin-bottom: 16px;
}

.input-group label {
  display: block;
  font-size: 0.8rem;
  font-weight: 500;
  color: var(--text-secondary);
  margin-bottom: 7px;
}

.input-group input {
  width: 100%;
  background: var(--bg-input);
  border: 1px solid var(--border-default);
  border-radius: 10px;
  padding: 11px 14px;
  color: var(--text-primary);
  font-size: 0.92rem;
  outline: none;
  transition:
    border-color 0.2s ease,
    box-shadow 0.2s ease;
}

.input-group input:focus {
  border-color: var(--accent);
  box-shadow: 0 0 0 3px var(--accent-soft);
}

.auth-submit {
  margin-top: 6px;
  margin-bottom: 16px;
}

.auth-toggle {
  text-align: center;
  font-size: 0.84rem;
  color: var(--text-secondary);
}

.toggle-link {
  background: none;
  border: none;
  color: var(--accent-hover);
  cursor: pointer;
  font-weight: 600;
  margin-left: 4px;
}

.toggle-link:hover {
  text-decoration: underline;
}

.auth-msg {
  margin-top: 14px;
  padding: 10px 12px;
  border-radius: 8px;
  text-align: center;
  font-size: 0.82rem;
  color: var(--success);
  background: var(--success-soft);
  border: 1px solid var(--success-border);
}

.auth-msg.error {
  color: var(--danger);
  background: var(--danger-soft);
  border-color: var(--danger-border);
}

@media (max-width: 960px) {
  .studio-hero {
    grid-template-columns: 1fr;
    gap: 28px;
  }
  .bento-showcase {
    grid-template-columns: 1fr;
  }
  .rag-spotlight {
    flex-direction: column;
    align-items: stretch;
  }
  .kb-trigger-btn {
    justify-content: center;
  }
}

@media (max-width: 720px) {
  .nav-content {
    padding: 0 16px;
  }
  .status-pill {
    display: none;
  }
  .main-container {
    padding: 24px 16px 60px;
  }
  .hero-metrics {
    grid-template-columns: 1fr;
  }
  .card-grid,
  .card-grid.is-list {
    grid-template-columns: 1fr;
  }
  .card-grid.is-list .project-card {
    flex-direction: column;
    align-items: stretch;
  }
  .card-grid.is-list .action-dock {
    border-left: none;
    border-top: 1px solid var(--border-subtle);
    padding: 12px 14px 14px;
  }
  .card-grid.is-list .delete-btn {
    top: 12px;
    transform: none;
  }
  .section-header {
    align-items: stretch;
    flex-direction: column;
  }
  .library-tools {
    width: 100%;
  }
  .library-search {
    flex: 1;
    width: auto;
  }
  .sidebar-panel {
    width: 100%;
    max-width: 100vw;
    right: -100vw;
  }
  .sidebar-header {
    padding: 14px 16px;
  }
  .sidebar-body {
    padding: 18px 16px 36px;
  }
  .mode-segmented {
    grid-template-columns: 1fr;
  }
  .result-actions {
    justify-content: stretch;
  }
  .result-actions button {
    flex: 1;
  }
  .evidence-search-form,
  .follow-up-box {
    grid-template-columns: 1fr;
  }
  .follow-up-box button {
    min-height: 44px;
  }
  .evidence-search-results button {
    grid-template-columns: 56px minmax(0, 1fr);
  }
  .evidence-search-results small {
    display: none;
  }
  body.overlay-open {
    overflow: hidden;
  }
}

@media (prefers-reduced-motion: reduce) {
  *,
  *::before,
  *::after {
    animation-duration: 0.01ms !important;
    animation-iteration-count: 1 !important;
    scroll-behavior: auto !important;
    transition-duration: 0.01ms !important;
  }
}

@keyframes spin {
  to {
    transform: rotate(360deg);
  }
}

@keyframes fadeUp {
  from {
    opacity: 0;
    transform: translateY(14px);
  }
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

@keyframes pulse-dot {
  0%,
  100% {
    opacity: 1;
    transform: scale(1);
  }
  50% {
    opacity: 0.45;
    transform: scale(0.85);
  }
}
</style>
