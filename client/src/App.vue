<template>
  <div class="app-stage">
    <div v-if="showTaskCenter" class="task-mask" @click.self="closeActiveOverlay">
      <div ref="taskCenterWrap" class="task-center-popover" role="dialog" aria-label="后台任务中心">
        <div class="task-center-head">
          <div class="task-center-title">
            <strong>后台任务</strong>
            <span class="task-center-count">{{ backgroundTasks.length }}</span>
          </div>
          <div class="task-center-head-actions">
            <button
              type="button"
              class="task-center-refresh"
              :disabled="taskCenterLoading"
              @click="refreshTaskCenter"
            >
              {{ taskCenterLoading ? '刷新中…' : '刷新' }}
            </button>
            <button
              type="button"
              class="task-center-close"
              aria-label="关闭后台任务面板"
              @click="showTaskCenter = false"
            >
              ×
            </button>
          </div>
        </div>

        <div v-if="!currentUser" class="task-center-empty">登录后可查看你的后台任务进度</div>
        <div v-else-if="backgroundTasks.length === 0" class="task-center-empty">
          当前没有正在进行的后台任务
        </div>
        <ul v-else class="task-center-list">
          <li v-for="task in backgroundTasks" :key="task.id" class="task-center-item">
            <div class="task-center-item-top">
              <span class="task-type-tag" :class="`is-${task.type}`">
                {{ TASK_TYPE_LABELS[task.type] || '后台任务' }}
              </span>
              <span class="task-state-tag" :class="`is-${String(task.state || '').toLowerCase()}`">
                {{ formatTaskStateLabel(task) }}
              </span>
            </div>
            <div class="task-center-filename" :title="task.filename">{{ task.filename }}</div>
            <div v-if="task.phase" class="task-center-phase">{{ task.phase }}</div>
            <div v-if="task.goal" class="task-center-goal" :title="task.goal">
              目标：{{ task.goal }}
            </div>
            <div v-if="task.mediaId != null" class="task-center-item-actions">
              <button type="button" class="task-center-open-btn" @click="openBackgroundTask(task)">
                {{ task.type === 'transcription' ? '查看转写' : '查看进度' }}
              </button>
            </div>
          </li>
        </ul>
      </div>
    </div>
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

    <KnowledgeBasePage
      v-if="kbRoute"
      :current-user="currentUser"
      :videos="list"
      :videos-loading="listLoading"
      :more-videos="hasMore"
      @load-more="fetchList({ more: true, limit: 50 })"
      @back="navigateHome"
      @jump="jumpFromKnowledgeBase"
      @login="openAuthModal"
      @refresh-videos="fetchList({ limit: 50 })"
      @notify="({ message: m, isError }) => showMsg(m, isError)"
    />
    <template v-else-if="!agentRoute">
      <LibraryPage
        v-model="searchQuery"
        :videos="list"
        :tasks="activeTaskByMedia"
        :deleting="deletingId"
        :loading="listLoading"
        :error="listError"
        :has-more="hasMore"
        :uploading="uploading"
        :resume="!!resumeHint"
        @refresh="fetchList({ notify: true })"
        @more="fetchList({ more: true })"
        @delete="deleteItem"
        @download="downloadAudio"
        @transcribe="transcribe"
        @analyze="openAgentInNewTab"
      >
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
        <p
          v-if="message"
          role="status"
          class="upload-message"
          :class="{ 'upload-error': messageIsError }"
        >
          {{ message }}
        </p>
        <template #audio>
          <div v-if="audioDownload" class="floating-action-row">
            <button type="button" class="secondary-btn" @click="audioDownload.abort()">
              取消音频下载 {{ audioBytes ? formatBytes(audioBytes) : '' }}
            </button>
          </div></template
        >
      </LibraryPage>
      <div
        class="sidebar-backdrop"
        v-if="sidebar.visible && sidebar.type === 'text'"
        @click="closeSidebar"
      ></div>
      <div
        ref="sidebarPanel"
        class="sidebar-panel"
        :class="{ 'is-open': sidebar.visible && sidebar.type === 'text' }"
        :inert="!(sidebar.visible && sidebar.type === 'text')"
        role="dialog"
        aria-modal="true"
        tabindex="-1"
        :aria-label="sidebar.title || '任务详情'"
        @keydown="trapPanelFocus($event, sidebarPanel)"
      >
        <div class="sidebar-header">
          <div class="sidebar-title">
            <span class="icon">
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
          <button class="close-btn" @click="closeSidebar" aria-label="关闭转写面板">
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
          <div v-if="sidebar.loading" class="agent-running">
            <div class="loading-state">
              <div class="quantum-loader small"></div>
              <p aria-live="polite">{{ loadingHeadline }}</p>
              <p v-if="sidebar.streamOffline" class="stream-offline" role="status">
                连接中断，正在自动重连（第 {{ sidebar.streamRetry }} 次）· 任务仍在服务端继续
              </p>
              <p class="loading-hint">可以关闭本面板，任务会在后台继续，完成后会通知你</p>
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
    </template>
    <div v-else-if="!currentUser" class="agent-page-card agent-auth-gate">
      <h2>请先登录后查看 Video Agent</h2>
      <p>当前页面对应视频 #{{ agentRoute.mediaId }}，登录后将自动载入原片与分析结果。</p>
      <div class="agent-auth-actions">
        <button type="button" class="agent-run-btn" @click="openAuthModal">登录 / 注册</button>
        <button type="button" class="secondary-btn" @click="navigateHome">返回首页</button>
      </div>
    </div>
    <div v-else ref="sidebarBody">
      <NoteReader
        :key="agentRoute.mediaId"
        ref="noteReader"
        :title="agentPageTitle"
        :html="renderedMarkdown"
        :busy="sidebar.loading"
        :reading="reading"
        :duration="duration"
        :can-edit="!!(sidebar.plan?.tasks?.length || sidebar.documents?.chapters?.length)"
        @seek="seekVideo"
        @copy="copyResult"
        @export="downloadResult"
        @restart="startNewAnalysis"
        @revise="openRevision"
      >
        <template #player>
          <div
            v-if="sidebar.playbackUrl || sidebar.playbackLoading || sidebar.playbackError"
            class="video-evidence"
          >
            <video
              v-if="sidebar.playbackUrl"
              ref="videoPlayer"
              @loadedmetadata="duration = $event.target.duration"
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
          </div>
        </template>
        <div v-if="sidebar.mode === 'compose'" class="agent-composer">
          <h3 class="explore-title">你想从这个视频中了解什么？</h3>
          <div v-if="sidebar.insight" class="agent-meta-block">
            <strong>视频概览</strong>
            <p>{{ sidebar.insight.summary }}</p>
          </div>
          <div v-else class="insight-line">
            <MediaProgress
              v-if="sidebar.preparing"
              mode="prepare"
              :snapshot="sidebar.insightProgress"
              :status-message="sidebar.insightMessage"
              :fallback="sidebar.insightMessage"
            />
            <template v-else>
              <button type="button" @click="preview(true)">
                {{ sidebar.insightError ? '重新生成概览与推荐' : '生成视频概览与推荐' }}
              </button>
              <small v-if="sidebar.insightError" role="alert">{{ sidebar.insightError }}</small>
              <small v-else>生成推荐会调用模型，也可以直接输入分析目标。</small>
            </template>
          </div>
          <div v-if="sidebar.insight?.suggestions?.length" class="goal-chips" aria-label="推荐探索">
            <span class="goal-chips-label">推荐方向 · 点击填入后可编辑</span>
            <div class="goal-chips-list">
              <button
                v-for="chip in sidebar.insight.suggestions"
                :key="chip"
                type="button"
                class="goal-chip"
                @click="sidebar.goal = chip"
              >
                {{ chip }}
              </button>
            </div>
          </div>
          <p v-if="sidebar.resumeGoal || sidebar.statusMessage" role="status">
            {{ sidebar.statusMessage }}
          </p>
          <CollapsibleCard
            v-if="sidebar.progress?.draft"
            :key="`saved-draft-${sidebar.mediaId}`"
            title="已保存的草稿"
            :badge="draftSizeBadge"
            :preview="draftPreview"
            scrollable
            collapse-label="收起草稿"
          >
            <div
              class="markdown-content draft-markdown"
              v-html="renderMarkdown(sidebar.progress.draft)"
              @click="seekEvidence"
            />
          </CollapsibleCard>
          <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
          <textarea
            v-model="sidebar.goal"
            aria-label="分析目标"
            maxlength="500"
            placeholder="输入分析目标，留空生成完整图文笔记（Ctrl / ⌘ + Enter 提交）"
            @keydown.ctrl.enter.prevent="submitAgent"
            @keydown.meta.enter.prevent="submitAgent"
          ></textarea>
          <p v-if="sidebar.goal.length > 400" class="field-counter">
            已输入 {{ sidebar.goal.length }} / 500 字
          </p>
          <button
            type="button"
            class="agent-run-btn"
            :disabled="sidebar.loading"
            @click="submitAgent"
          >
            点击分析
          </button>
        </div>

        <div v-else-if="sidebar.loading" class="agent-running">
          <MediaProgress
            :snapshot="sidebar.mediaProgress"
            :stage="sidebar.stage"
            :status-message="sidebar.statusMessage"
            :actions="sidebar.actions"
            :tasks="sidebar.progress?.tasks"
            :elapsed="elapsedLabel"
            :fallback="loadingHeadline"
          />
          <p v-if="sidebar.streamOffline" class="stream-offline" role="status">
            连接中断，正在自动重连（第 {{ sidebar.streamRetry }} 次）· 任务仍在服务端继续
          </p>
          <form v-if="sidebar.runId" class="agent-composer" @submit.prevent="sendSteering">
            <label for="agent-direction">补充本次要求 · 每条要求按发送顺序追加</label>
            <textarea
              id="agent-direction"
              v-model="sidebar.steering"
              maxlength="500"
              placeholder="例如，补充片尾的注意事项，并保留原文时间"
            />
            <button
              type="submit"
              class="agent-run-btn"
              :disabled="!sidebar.steering?.trim() || sidebar.steeringBusy"
            >
              发送补充要求
            </button>
          </form>
          <div v-if="sidebar.runId" class="result-actions">
            <button :disabled="sidebar.controlling" @click="control('PAUSE')">
              暂停并保留进度
            </button>
            <button :disabled="sidebar.controlling" @click="control('CANCEL')">取消任务</button>
          </div>
          <CollapsibleCard
            v-if="sidebar.progress?.tasks?.length"
            :key="`tasks-${sidebar.mediaId}`"
            title="调查进度"
            :badge="taskSummaryBadge"
            :preview="activeTaskPreview"
            scrollable
            collapse-label="收起调查进度"
          >
            <ul class="task-progress-list">
              <li v-for="task in sidebar.progress.tasks" :key="task.id" class="task-progress-item">
                <span
                  class="task-status-pill"
                  :class="`is-${String(task.status || 'open').toLowerCase()}`"
                >
                  {{ TASK_STATUS_LABELS[task.status] || task.status }}
                </span>
                <span class="task-progress-text">
                  <strong>{{ task.title }}</strong>
                  <small v-if="task.reason">{{ task.reason }}</small>
                </span>
              </li>
            </ul>
          </CollapsibleCard>
          <CollapsibleCard
            v-if="sidebar.progress?.draft"
            :key="`draft-${sidebar.mediaId}`"
            title="当前草稿"
            :badge="draftSizeBadge"
            :preview="draftPreview"
            scrollable
            collapse-label="收起草稿"
          >
            <div
              class="markdown-content draft-markdown"
              v-html="renderMarkdown(sidebar.progress.draft)"
              @click="seekEvidence"
            />
          </CollapsibleCard>
          <CollapsibleCard
            v-if="sidebar.actions.length"
            :key="`steps-${sidebar.mediaId}`"
            title="执行步骤"
            :badge="`共 ${sidebar.actions.length} 步`"
            :preview="latestActionPreview"
            scrollable
            collapse-label="收起步骤"
          >
            <ol class="step-log-list" aria-label="最近工具调用">
              <li
                v-for="(step, index) in sidebar.actions"
                :key="index"
                class="step-log-item"
                :class="{ 'is-latest': index === sidebar.actions.length - 1 }"
              >
                <span class="step-log-index">{{ index + 1 }}</span>
                <span class="step-log-text">{{ step }}</span>
              </li>
            </ol>
          </CollapsibleCard>
          <CollapsibleCard
            v-if="sidebar.plan?.tasks?.length"
            :key="`plan-${sidebar.mediaId}`"
            title="修订要求"
            :badge="`共 ${sidebar.plan.tasks.length} 条`"
            collapse-label="收起修订要求"
          >
            <ol class="step-log-list">
              <li v-for="(task, index) in sidebar.plan.tasks" :key="task" class="step-log-item">
                <span class="step-log-index">{{ index + 1 }}</span>
                <span class="step-log-text">{{ task }}</span>
              </li>
            </ol>
          </CollapsibleCard>
          <CollapsibleCard
            v-if="traceStages.length"
            :key="`stages-${sidebar.mediaId}`"
            title="已完成阶段"
            :badge="`共 ${traceStages.length} 个阶段`"
            collapse-label="收起已完成阶段"
          >
            <AgentDiagnostics
              :trace="sidebar.trace"
              :trace-stages="traceStages"
              :show-title="false"
            />
          </CollapsibleCard>
          <p class="running-hint">可切换回资料库标签页，任务会在后台继续，完成后会自动更新</p>
        </div>
        <div v-else>
          <p v-if="sidebar.error" class="inline-error">{{ sidebar.error }}</p>
          <button class="secondary-btn" @click="startNewAnalysis">重新设置分析目标</button>
        </div>
        <template #appendix>
          <p v-if="sidebar.error" class="inline-error" role="alert">{{ sidebar.error }}</p>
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
          <details
            v-if="sidebar.content"
            :key="sidebar.mediaId"
            class="agent-inspector document-history"
            @toggle="toggleHistory"
          >
            <summary>文稿历史 · 所有分析目标</summary>
            <div v-if="sidebar.history" class="agent-inspector-content">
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
                {{ entry.createdAt.replace('T', ' ').slice(0, 16) }} · {{ entry.title }}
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
            </div>
          </details>
          <details
            v-if="
              sidebar.plan?.tasks?.length ||
              sidebar.documents?.chapters?.length ||
              traceStages.length
            "
            class="agent-inspector"
            ref="analysisDetails"
          >
            <summary>分析详情</summary>
            <div class="agent-inspector-content">
              <div v-if="sidebar.evaluation?.sourceSegments" class="agent-meta-block">
                <span class="meta-label">证据分布</span>
                <p>
                  文稿引用了 {{ sidebar.evaluation.referencedSegments }} /
                  {{ sidebar.evaluation.sourceSegments }}
                  个原始时间片段。该数字只反映引用范围，不能证明内容完整或结论正确。
                </p>
              </div>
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
                  <div v-for="(_, index) in sidebar.planDraft" :key="index" class="plan-editor-row">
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
                  <button v-if="sidebar.planDraft.length < 5" type="button" @click="addPlanTask">
                    添加修订要求
                  </button>
                  <div class="plan-editor-actions">
                    <button type="button" @click="cancelPlanEdit">取消</button>
                    <button type="button" :disabled="sidebar.rerunLoading" @click="rerunWithPlan">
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
              <AgentDiagnostics
                :trace="sidebar.trace"
                :trace-stages="traceStages"
                :evaluation="sidebar.evaluation"
              />
            </div>
          </details>
        </template>
        <template #search>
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
          </div></template
        >
        <template #follow>
          <div class="follow-up-box">
            <div
              v-if="sidebar.followUpDraft"
              ref="streamPreview"
              class="follow-up-preview"
              aria-label="追问回答预览"
            >
              {{ sidebar.followUpDraft }}
            </div>
            <VmIcon name="spark" />
            <textarea
              v-model="sidebar.followUp"
              rows="1"
              @keydown.enter.exact="enterFollowUp"
              aria-label="基于视频继续追问"
              maxlength="500"
              placeholder="基于这节课追问…"
              @keydown.ctrl.enter.prevent="submitFollowUp"
              @keydown.meta.enter.prevent="submitFollowUp"
            ></textarea>
            <button v-if="sidebar.followUpLoading" type="button" @click="stopFollowUp">
              停止回答
            </button>
            <button
              v-else
              :disabled="!sidebar.followUp.trim()"
              aria-label="追问"
              title="追问"
              @click="submitFollowUp"
            >
              <VmIcon name="up" />
            </button>
            <div v-if="sidebar.followUpLoading" class="follow-up-progress">
              <span role="status">{{ sidebar.followUpPhase }}</span>
              <div class="follow-up-track" role="progressbar" aria-label="正在分析追问"></div>
              <span role="timer">已等待 {{ elapsedLabel || '00:00' }}</span>
            </div>
          </div>
        </template>
      </NoteReader>
    </div>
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
  </div>
</template>
<script setup>
import { useAudioDownload } from './useAudioDownload.js'
import { formatBytes } from './chunkUpload.js'
import { foldNoteAppendix, renderMarkdown } from './markdown.js'
import AgentDiagnostics from './components/AgentDiagnostics.vue'
import { useVideoUpload } from './useVideoUpload.js'
import AuthDialog from './components/AuthDialog.vue'
import { computed, nextTick, ref, watch, onMounted, onUnmounted } from 'vue'
import { apiRequest, captureAuthSession, clearAuthToken, hasAuthToken, setAuthToken } from './api'
import {
  buildAgentUrl,
  buildKnowledgeUrl,
  formatAgentDocumentTitle,
  isKnowledgeRoute,
  parseAgentRoute,
} from './agentRoute.js'
import { createTaskStreams } from './taskEvents'
import { mergeBackgroundTasks, subscribeTaskChanges } from './taskSync.js'
import { offlineMarkdown } from './offlineMarkdown.js'
import { useAnalysisWorkspace } from './useAnalysisWorkspace'
import MediaProgress from './MediaProgress.vue'
import CollapsibleCard from './components/CollapsibleCard.vue'
import { provide } from 'vue'
import NoteReader from './components/NoteReader.vue'
import VmIcon from './components/VmIcon.vue'
import { defineAsyncComponent } from 'vue'
const LibraryPage = defineAsyncComponent(() => import('./components/LibraryPage.vue'))
const UploadPanel = defineAsyncComponent(() => import('./components/UploadPanel.vue'))
const KnowledgeBasePage = defineAsyncComponent(() => import('./components/KnowledgeBasePage.vue'))

// --- 独立页面路由状态（/agent/:id 与 /kb） ---
const agentRoute = ref(
  typeof window !== 'undefined'
    ? parseAgentRoute(window.location.pathname, window.location.search)
    : null,
)
const kbRoute = ref(
  typeof window !== 'undefined' ? isKnowledgeRoute(window.location.pathname) : false,
)
const agentPageTitle = computed(() => {
  if (sidebar.value.title) return sidebar.value.title
  if (!agentRoute.value) return 'Video Agent'
  return `Video Agent · ${agentRoute.value.title || `视频 #${agentRoute.value.mediaId}`}`
})

// --- 变量定义 ---
const THEME_STORAGE_KEY = 'vidmind:appearance-v2'
const MESSAGE_TIMEOUT_MS = 4000
const theme = ref(
  typeof localStorage !== 'undefined' && localStorage.getItem(THEME_STORAGE_KEY) === 'dark'
    ? 'dark'
    : 'light',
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
const videoPlayer = ref(null)
const duration = ref(0),
  noteReader = ref(null),
  analysisDetails = ref(null)
function enterFollowUp(event) {
  if (event.isComposing) return
  event.preventDefault()
  if (!sidebar.value.followUpLoading && sidebar.value.followUp.trim()) submitFollowUp()
}
async function openRevision() {
  if (!analysisDetails.value) return
  analysisDetails.value.open = true
  startPlanEdit()
  await nextTick()
  analysisDetails.value.scrollIntoView({ block: 'start', behavior: 'smooth' })
  analysisDetails.value.querySelector('input')?.focus({ preventScroll: true })
}
const sidebarPanel = ref(null)
const sidebarBody = ref(null)

const deletingId = ref(null)
const isOffline = ref(typeof navigator !== 'undefined' && navigator.onLine === false)
const activeTasks = ref([])
const serverTasks = ref([])
const showTaskCenter = ref(false)
const taskCenterLoading = ref(false)
const taskCenterWrap = ref(null)
let serverTasksSignature = ''
let serverTasksTimer = null
let activeTasksRequestVersion = 0
let unsubscribeTaskSync = () => {}
const elapsedSeconds = ref(0)

const TASK_TYPE_LABELS = {
  ai: 'Video Agent',
  transcription: '语音转写',
  import: '链接导入',
  upload: '视频上传',
}

const formatTaskStateLabel = (task) => {
  if (!task) return ''
  if (task.state === 'QUEUED') return '排队中'
  if (task.state === 'PAUSING') return '暂停中'
  return Number.isFinite(task.percent) ? `进行中 ${task.percent}%` : '进行中'
}

const mediaById = computed(() => {
  const map = new Map()
  for (const item of list.value) map.set(String(item.id), item)
  return map
})

const backgroundTasks = computed(() =>
  mergeBackgroundTasks({
    serverTasks: serverTasks.value,
    localStreams: activeTasks.value,
    mediaById: mediaById.value,
    uploading: uploading.value,
    uploadProgress: uploadProgress.value,
  }),
)

const currentUser = ref(null)
const showAuthModal = ref(false)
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
  for (const task of serverTasks.value) {
    if (task?.mediaId == null) continue
    const key = String(task.mediaId)
    if (!tasks.has(key)) tasks.set(key, task)
  }
  for (const task of activeTasks.value) {
    const key = String(task.id)
    if (!tasks.has(key)) tasks.set(key, task)
  }
  return tasks
})

const systemStatusText = computed(() => {
  if (isOffline.value) return '网络已断开'
  if (uploading.value && backgroundTasks.value.length === 1) {
    return uploadProgress.value.percent !== null
      ? `上传 ${uploadProgress.value.percent}%`
      : '上传中'
  }
  if (backgroundTasks.value.length) return `后台任务 ${backgroundTasks.value.length}`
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
  openAgent: (media) => openAgentInNewTab(media),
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
  if (kbRoute.value || agentRoute.value) return
  listRequestVersion++
  searchTimer = setTimeout(() => fetchList(), 250)
})
const fetchList = async ({ notify = false, more = false, limit = null } = {}) => {
  const requestVersion = ++listRequestVersion
  const isCurrentSession = captureAuthSession()
  const isCurrentRequest = () => requestVersion === listRequestVersion && isCurrentSession()
  if (!currentUser.value) {
    list.value = []
    return list.value
  }
  const pageLimit = limit || (kbRoute.value ? 50 : 24)
  listLoading.value = true
  listError.value = ''
  try {
    // 带时间戳绕开浏览器缓存，避免删除/新增之后列表还是旧的。
    const params = new URLSearchParams({
      limit: String(pageLimit),
      query: kbRoute.value ? '' : searchQuery.value.trim(),
    })
    if (more && list.value.length) params.set('before', String(list.value.at(-1).id))
    const res = await apiRequest(`/media/list?${params}&_t=${Date.now()}`)
    if (res.status === 401) return null
    if (!res.ok) throw new Error('加载视频列表失败')
    const media = await res.json()
    if (!isCurrentRequest()) return null
    hasMore.value = media.length === pageLimit
    list.value = more ? [...list.value, ...media] : media
    if (agentRoute.value && sidebar.value.mediaId === agentRoute.value.mediaId) {
      const matched = list.value.find((item) => item.id === agentRoute.value.mediaId)
      if (matched?.filename) sidebar.value.title = `Video Agent · ${matched.filename}`
    }
    if (!more && !agentRoute.value && !kbRoute.value) void fetchActiveTasks()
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

const scheduleActiveTaskPoll = () => {
  clearTimeout(serverTasksTimer)
  serverTasksTimer = null
  if (
    !currentUser.value ||
    isOffline.value ||
    (typeof document !== 'undefined' && document.hidden) ||
    (!serverTasks.value.length && !showTaskCenter.value)
  ) {
    return
  }
  serverTasksTimer = setTimeout(() => {
    void fetchActiveTasks()
  }, 5000)
}

const fetchActiveTasks = async ({ manual = false } = {}) => {
  if (!currentUser.value || isOffline.value) {
    serverTasks.value = []
    serverTasksSignature = ''
    return []
  }
  const requestVersion = ++activeTasksRequestVersion
  const isCurrentSession = captureAuthSession()
  if (manual) taskCenterLoading.value = true
  try {
    const res = await apiRequest(`/analysis/active-tasks?_t=${Date.now()}`)
    if (!res.ok || requestVersion !== activeTasksRequestVersion || !isCurrentSession()) return null
    const next = await res.json()
    if (requestVersion !== activeTasksRequestVersion || !isCurrentSession()) return null
    const normalized = Array.isArray(next) ? next : []
    const prevIds = new Set(serverTasks.value.map((t) => String(t.id)))
    const nextIds = new Set(normalized.map((t) => String(t.id)))
    const finishedAny = [...prevIds].some((id) => !nextIds.has(id))
    const nextSig = JSON.stringify(normalized)
    if (nextSig !== serverTasksSignature) {
      serverTasksSignature = nextSig
      serverTasks.value = normalized
    }
    if (finishedAny && !agentRoute.value) {
      void fetchList()
    }
    return normalized
  } catch {
    return null
  } finally {
    if (manual && requestVersion === activeTasksRequestVersion) taskCenterLoading.value = false
    if (isCurrentSession()) scheduleActiveTaskPoll()
  }
}

const toggleTaskCenter = () => {
  showTaskCenter.value = !showTaskCenter.value
  if (showTaskCenter.value && currentUser.value) {
    void fetchActiveTasks({ manual: true })
  } else {
    scheduleActiveTaskPoll()
  }
}

const refreshTaskCenter = () => {
  if (!currentUser.value) return
  void fetchActiveTasks({ manual: true })
  if (!agentRoute.value) void fetchList()
}

const openBackgroundTask = (task) => {
  showTaskCenter.value = false
  if (!task || task.mediaId == null) return
  if (task.type === 'transcription') {
    if (kbRoute.value || agentRoute.value) navigateHome()
    void transcribe(task.mediaId)
    return
  }
  const target = mediaById.value.get(String(task.mediaId)) || {
    id: task.mediaId,
    filename: task.filename,
  }
  openAgentInNewTab(target)
}

const handleDocumentClick = (event) => {
  if (!showTaskCenter.value) return
  if (taskCenterWrap.value && !taskCenterWrap.value.contains(event.target)) {
    showTaskCenter.value = false
    scheduleActiveTaskPoll()
  }
}

const handleWindowFocusOrVisible = () => {
  if (!currentUser.value || isOffline.value) return
  if (typeof document !== 'undefined' && document.hidden) {
    clearTimeout(serverTasksTimer)
    serverTasksTimer = null
    return
  }
  void fetchActiveTasks()
  if (!agentRoute.value) void fetchList()
}

const {
  sidebar,
  traceStages,
  renderedMarkdown,
  transcribe,
  closeSidebar,
  openAgent,
  preview,
  control,
  submitAgent,
  sendSteering,
  startNewAnalysis,
  startPlanEdit,
  cancelPlanEdit,
  addPlanTask,
  removePlanTask,
  browseHistory,
  rerunWithPlan,
  submitFollowUp,
  stopFollowUp,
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

const reading = computed(
  () => sidebar.value.mode === 'result' && !sidebar.value.loading && !!sidebar.value.content,
)
watch(
  () => sidebar.value.mediaId,
  () => {
    duration.value = 0
  },
)
const streamPreview = ref(null)
watch(
  () => sidebar.value.followUpDraft,
  async (draft) => {
    const box = streamPreview.value
    if (!draft || (box && box.scrollHeight - box.scrollTop - box.clientHeight > 32)) return
    await nextTick()
    const target = streamPreview.value
    if (target) target.scrollTop = target.scrollHeight
  },
)

/** 追问的答案追加在长文末尾，主动滚过去，否则用户会以为“点了没反应”。 */
const scrollToLatestAnswer = async () => {
  noteReader.value?.closePanel()
  await nextTick()
  const container = sidebarBody.value?.querySelector('.answer-document')
  if (!container) return
  const anchor =
    [...container.querySelectorAll('h2')]
      .reverse()
      .find((el) => el.textContent.trim() === '追问') ?? container.lastElementChild
  anchor?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

let pendingSeek
const seekVideo = (seconds) => {
  noteReader.value?.openPlayer()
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
  if (!reading.value) player.scrollIntoView({ behavior: 'smooth', block: 'nearest' })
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
const loadAgentRoute = async (route) => {
  if (!route || !currentUser.value) return
  const matched = list.value.find((item) => item.id === route.mediaId)
  const target = matched || {
    id: route.mediaId,
    filename: route.title || `视频 #${route.mediaId}`,
  }
  if (route.startSeconds !== null) {
    pendingKbJump = { mediaId: route.mediaId, seconds: route.startSeconds }
  }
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

const navigateToAgent = (item, { startSeconds = null } = {}) => {
  if (!item?.id) return
  const url = buildAgentUrl(item, { startSeconds })
  window.history.pushState({}, '', url)
  kbRoute.value = false
  const next = parseAgentRoute(window.location.pathname, window.location.search)
  agentRoute.value = next
  if (next && currentUser.value) void loadAgentRoute(next)
  window.scrollTo({ top: 0, behavior: 'auto' })
}

const openAgentInNewTab = (item, { startSeconds = null } = {}) => {
  if (!item?.id) return
  const url = buildAgentUrl(item, { startSeconds })
  const popup = window.open(url, '_blank')
  if (popup) {
    try {
      popup.opener = null
    } catch {}
    return
  }
  // 异步上传完成等非点击触发场景可能被浏览器拦截弹窗，自动退回当前页跳转。
  navigateToAgent(item, { startSeconds })
}

const navigateToKnowledge = () => {
  if (!currentUser.value) {
    openAuthModal()
    return
  }
  clearTimeout(searchTimer)
  const url = buildKnowledgeUrl()
  window.history.pushState({}, '', url)
  agentRoute.value = null
  kbRoute.value = true
  pendingKbJump = null
  closeSidebar()
  window.scrollTo({ top: 0, behavior: 'auto' })
  if (currentUser.value) void fetchList({ limit: 50 })
}

const navigateHome = () => {
  if (!agentRoute.value && !kbRoute.value) return
  window.history.pushState({}, '', '/')
  agentRoute.value = null
  kbRoute.value = false
  pendingKbJump = null
  closeSidebar()
  window.scrollTo({ top: 0, behavior: 'auto' })
  if (currentUser.value) void fetchList({ notify: !list.value.length })
}

const syncRouteFromLocation = () => {
  const nextAgent = parseAgentRoute(window.location.pathname, window.location.search)
  const nextKb = isKnowledgeRoute(window.location.pathname)
  agentRoute.value = nextAgent
  kbRoute.value = nextKb
  if (nextAgent) {
    if (currentUser.value) void loadAgentRoute(nextAgent)
  } else if (nextKb) {
    pendingKbJump = null
    closeSidebar()
    if (currentUser.value) void fetchList({ limit: 50 })
  } else {
    pendingKbJump = null
    closeSidebar()
    if (currentUser.value && !list.value.length) void fetchList()
  }
}

const jumpFromKnowledgeBase = (hit) => {
  const target = list.value.find((item) => item.id === hit.mediaId) || {
    id: hit.mediaId,
    filename: hit.filename,
  }
  const startSeconds = Number(hit.startMs || 0) / 1000
  openAgentInNewTab(target, { startSeconds })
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

const TASK_STATUS_LABELS = {
  OPEN: '调查中',
  DONE: '已完成',
  EXCLUDED: '已排除',
  UNRESOLVED: '待核实',
}

const draftSizeBadge = computed(() => {
  const draft = String(sidebar.value.progress?.draft || '').trim()
  if (!draft) return ''
  const chars = draft.length
  const sizeLabel = chars >= 1000 ? `约 ${(chars / 1000).toFixed(1)}k 字` : `约 ${chars} 字`
  const sections = (draft.match(/^#{1,3}\s+/gm) || []).length
  return sections > 0 ? `${sections} 节 · ${sizeLabel}` : sizeLabel
})

const draftPreview = computed(() => {
  const draft = String(sidebar.value.progress?.draft || '')
  const line = draft
    .split(/\r?\n/)
    .map((item) => item.replace(/^#+\s*/, '').trim())
    .find(Boolean)
  if (!line) return '点击展开阅读当前生成草稿'
  return line.length > 68 ? `${line.slice(0, 68)}…` : line
})

const taskSummaryBadge = computed(() => {
  const tasks = sidebar.value.progress?.tasks || []
  if (!tasks.length) return ''
  const settled = tasks.filter((t) => t && t.status && t.status !== 'OPEN').length
  const unresolved = tasks.filter((t) => t?.status === 'UNRESOLVED').length
  return unresolved > 0
    ? `已完成 ${settled} / ${tasks.length} · ${unresolved} 项待核实`
    : `已完成 ${settled} / ${tasks.length}`
})

const activeTaskPreview = computed(() => {
  const tasks = sidebar.value.progress?.tasks || []
  const current = tasks.find((t) => t?.status === 'OPEN') || tasks.at(-1)
  if (!current?.title) return ''
  const label = TASK_STATUS_LABELS[current.status] || current.status || ''
  return label ? `${label}：${current.title}` : current.title
})

const latestActionPreview = computed(() => {
  const latest = sidebar.value.actions?.at(-1)
  return latest ? `最新：${latest}` : ''
})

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
  if (await copyToClipboard(sidebar.value.type === 'ai' ? foldNoteAppendix(content) : content))
    showMsg(`${label}已复制`)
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

const exportDocument = async (content, suffix = '') => {
  if (!content) {
    showMsg('还没有可导出的内容', true)
    return
  }
  const isMarkdown = sidebar.value.type === 'ai'
  const name = resultFileBaseName()
  if (isMarkdown) {
    try {
      content = await offlineMarkdown(foldNoteAppendix(content))
    } catch (error) {
      showMsg('离线导出失败，' + error.message, true)
      return
    }
  }
  const blob = new Blob([content], {
    type: isMarkdown ? 'text/markdown;charset=utf-8' : 'text/plain;charset=utf-8',
  })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `${name}${suffix}.${isMarkdown ? 'md' : 'txt'}`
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
  if (showTaskCenter.value) {
    showTaskCenter.value = false
    scheduleActiveTaskPoll()
  } else if (showAuthModal.value) closeAuthModal()
  else if (!agentRoute.value && !kbRoute.value && sidebar.value.visible) closeSidebar()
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
      if (agentRoute.value) void loadAgentRoute(agentRoute.value)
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
      if (agentRoute.value) void loadAgentRoute(agentRoute.value)
    } catch {}
  }
}
const resetSessionState = (removeUser = true) => {
  pendingSeek?.abort()
  audioDownload.value?.abort()
  resetUpload()
  listRequestVersion += 1
  activeTasksRequestVersion += 1
  clearTimeout(serverTasksTimer)
  serverTasksTimer = null
  serverTasks.value = []
  serverTasksSignature = ''
  showTaskCenter.value = false
  authRequestVersion += 1
  authLoading.value = false
  deletingId.value = null
  listLoading.value = false
  listError.value = ''
  taskStreams.stopAll()
  resetWorkspace()
  currentUser.value = null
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
  () =>
    (!agentRoute.value &&
      !kbRoute.value &&
      sidebar.value.visible &&
      sidebar.value.type === 'text') ||
    showAuthModal.value,
)
watch(overlayOpen, (open) => {
  document.body.classList.toggle('overlay-open', open)
})

watch(
  [agentRoute, kbRoute, () => sidebar.value.title],
  ([route, isKb, title]) => {
    if (typeof document !== 'undefined') {
      document.title = formatAgentDocumentTitle(route, title, isKb)
    }
  },
  { immediate: true },
)

watch(
  () => !agentRoute.value && sidebar.value.visible && sidebar.value.type === 'text',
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
  () => (sidebar.value.loading ? 'analysis' : sidebar.value.followUpLoading ? 'follow-up' : ''),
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

provide('workspace', {
  user: currentUser,
  initial: userInitial,
  theme,
  toggleTheme,
  logout,
  login: openAuthModal,
  home: navigateHome,
  ask: navigateToKnowledge,
  tasks: toggleTaskCenter,
  count: computed(() => backgroundTasks.value.length),
  status: systemStatusText,
  notify: showMsg,
})
onMounted(() => {
  applyTheme(theme.value)
  window.addEventListener('popstate', syncRouteFromLocation)
  window.addEventListener('storage', onExternalSession)
  window.addEventListener('auth-expired', handleAuthExpired)
  window.addEventListener('keydown', handleKeydown)
  window.addEventListener('online', handleOnline)
  window.addEventListener('offline', handleOffline)
  window.addEventListener('beforeunload', handleBeforeUnload)
  window.addEventListener('focus', handleWindowFocusOrVisible)
  document.addEventListener('visibilitychange', handleWindowFocusOrVisible)
  document.addEventListener('click', handleDocumentClick)
  unsubscribeTaskSync = subscribeTaskChanges(() => {
    if (!currentUser.value) return
    void fetchActiveTasks()
    if (!agentRoute.value) void fetchList()
  })
  const savedUser = localStorage.getItem('user')
  if (savedUser && hasAuthToken()) {
    try {
      currentUser.value = JSON.parse(savedUser)
    } catch (e) {}
  }
  fetchList({ notify: Boolean(currentUser.value) && !agentRoute.value })
  if (currentUser.value) void fetchActiveTasks()
  if (agentRoute.value && currentUser.value) {
    void loadAgentRoute(agentRoute.value)
  }
})
onUnmounted(() => {
  clearTimeout(searchTimer)
  clearTimeout(serverTasksTimer)
  unsubscribeTaskSync()
  audioDownload.value?.abort()
  pendingSeek?.abort()
  resetUpload()
  listRequestVersion += 1
  activeTasksRequestVersion += 1
  authRequestVersion += 1
  resetWorkspace()
  window.removeEventListener('popstate', syncRouteFromLocation)
  window.removeEventListener('storage', onExternalSession)
  window.removeEventListener('auth-expired', handleAuthExpired)
  window.removeEventListener('keydown', handleKeydown)
  window.removeEventListener('online', handleOnline)
  window.removeEventListener('offline', handleOffline)
  window.removeEventListener('beforeunload', handleBeforeUnload)
  window.removeEventListener('focus', handleWindowFocusOrVisible)
  document.removeEventListener('visibilitychange', handleWindowFocusOrVisible)
  document.removeEventListener('click', handleDocumentClick)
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

.task-mask {
  position: fixed;
  inset: 0;
  display: grid;
  place-items: center;
  z-index: 90;
  background: var(--bg-backdrop);
}
.task-center-popover {
  position: relative;
  width: min(380px, calc(100vw - 28px));
  max-height: 460px;
  display: flex;
  flex-direction: column;
  border-radius: var(--radius-lg);
  background: var(--bg-surface);
  border: 1px solid var(--border-default);
  box-shadow: var(--shadow-lg);
  z-index: 60;
  overflow: hidden;
}

.task-center-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 12px 14px;
  border-bottom: 1px solid var(--border-subtle);
  background: var(--bg-surface-2);
}

.task-center-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 0.88rem;
  color: var(--text-primary);
}

.task-center-count {
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--accent-soft);
  color: var(--accent-hover);
  font-size: 0.72rem;
  font-weight: 600;
  font-variant-numeric: tabular-nums;
}

.task-center-head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.task-center-refresh,
.task-center-close,
.task-center-open-btn {
  border-radius: 8px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface);
  color: var(--text-secondary);
  font-size: 0.75rem;
  cursor: pointer;
  transition: all 0.16s ease;
}

.task-center-refresh {
  padding: 4px 9px;
}

.task-center-close {
  width: 26px;
  height: 26px;
  font-size: 0.95rem;
  line-height: 1;
}

.task-center-refresh:hover:not(:disabled),
.task-center-close:hover,
.task-center-open-btn:hover {
  border-color: var(--accent-border);
  color: var(--accent-hover);
  background: var(--accent-soft);
}

.task-center-empty {
  padding: 24px 16px;
  text-align: center;
  font-size: 0.84rem;
  color: var(--text-muted);
}

.task-center-list {
  list-style: none;
  margin: 0;
  padding: 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
  overflow-y: auto;
}

.task-center-item {
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--border-subtle);
  background: var(--bg-surface-2);
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.task-center-item-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.task-type-tag,
.task-state-tag {
  padding: 2px 7px;
  border-radius: 999px;
  font-size: 0.7rem;
  font-weight: 600;
}

.task-type-tag {
  background: var(--accent-soft);
  color: var(--accent-hover);
}

.task-state-tag {
  background: rgba(56, 189, 248, 0.14);
  color: var(--accent-cyan);
  font-variant-numeric: tabular-nums;
}

.task-state-tag.is-pausing {
  background: rgba(251, 191, 36, 0.16);
  color: #fbbf24;
}

.task-center-filename {
  font-size: 0.85rem;
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.task-center-phase {
  font-size: 0.77rem;
  color: var(--text-secondary);
}

.task-center-goal {
  font-size: 0.74rem;
  color: var(--text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.task-center-item-actions {
  display: flex;
  justify-content: flex-end;
  margin-top: 2px;
}

.task-center-open-btn {
  padding: 4px 10px;
  font-weight: 500;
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

.explore-title {
  margin: 4px 0 8px;
  font-size: 1.15rem;
  letter-spacing: -0.01em;
}
.insight-line {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  align-items: center;
  margin-bottom: 12px;
}
.insight-line small {
  opacity: 0.75;
}
.insight-line button {
  color: var(--accent);
  font-weight: 600;
  background: none;
  padding: 6px 0;
  cursor: pointer;
  border: 0;
}
.agent-composer .goal-chip {
  white-space: normal;
  text-align: left;
  height: auto;
  line-height: 1.6;
}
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

.running-hint {
  margin: 0;
  text-align: center;
  color: var(--text-muted);
  font-size: 0.8rem;
}

.draft-markdown {
  font-size: 0.9rem;
}

.task-progress-list,
.step-log-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.task-progress-item,
.step-log-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 8px 10px;
  border-radius: 10px;
  background: var(--bg-surface);
  border: 1px solid var(--border-subtle);
  font-size: 0.84rem;
  line-height: 1.5;
}

.step-log-item.is-latest {
  border-color: var(--accent-border);
  background: var(--accent-soft);
}

.step-log-index {
  min-width: 22px;
  height: 22px;
  padding: 0 6px;
  border-radius: 999px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
  background: var(--bg-surface-3);
  color: var(--text-secondary);
  font-family: var(--font-mono);
  font-size: 0.72rem;
  font-weight: 600;
}

.step-log-item.is-latest .step-log-index {
  background: var(--accent-gradient);
  color: #fff;
}

.step-log-text {
  color: var(--text-body);
  word-break: break-word;
}

.task-status-pill {
  flex-shrink: 0;
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 0.72rem;
  font-weight: 600;
  background: var(--bg-surface-3);
  color: var(--text-secondary);
}

.task-status-pill.is-done {
  background: rgba(52, 211, 153, 0.14);
  color: var(--success, #34d399);
}

.task-status-pill.is-open {
  background: var(--accent-soft);
  color: var(--accent-hover);
}

.task-status-pill.is-unresolved {
  background: rgba(251, 191, 36, 0.16);
  color: #fbbf24;
}

.task-status-pill.is-excluded {
  background: rgba(148, 163, 184, 0.14);
  color: var(--text-muted);
}

.task-progress-text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.task-progress-text strong {
  color: var(--text-primary);
  font-weight: 500;
}

.task-progress-text small {
  color: var(--text-muted);
  font-size: 0.78rem;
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

/* 长文图文学习笔记排版 */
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
.markdown-content h3,
.markdown-content h4 {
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

.markdown-content h4 {
  font-size: 0.97rem;
  margin: 1em 0 0.45em;
  padding-left: 0.75em;
  border-left: 2px solid var(--border-subtle);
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

.markdown-content details + details {
  margin-top: 0.65rem;
}

.markdown-content details > :last-child {
  margin-bottom: 0;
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

.document-history {
  margin: 0 0 16px;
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

.follow-up-preview {
  grid-column: 1 / -1;
  max-height: min(32vh, 270px);
  overflow-y: auto;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  padding: 12px 16px;
  border-left: 3px solid var(--accent-cyan);
  background: var(--bg-surface-2);
  color: var(--text-primary);
  line-height: 1.75;
}

.follow-up-progress {
  grid-column: 1 / -1;
  display: flex;
  align-items: center;
  gap: 14px;
  color: var(--text-muted);
  font-size: 0.78rem;
  font-variant-numeric: tabular-nums;
}

.follow-up-track {
  flex: 1;
  height: 5px;
  overflow: hidden;
  border-radius: 999px;
  background: var(--accent-soft);
}

.follow-up-track::after {
  content: '';
  display: block;
  height: 100%;
  width: 36%;
  border-radius: inherit;
  background: var(--accent-gradient);
  animation: follow-up-sweep 1.6s ease-in-out infinite;
}

@keyframes follow-up-sweep {
  from {
    transform: translateX(-100%);
  }
  to {
    transform: translateX(280%);
  }
}

@media (prefers-reduced-motion: reduce) {
  .follow-up-track::after {
    animation: none;
    margin: auto;
  }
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

.agent-auth-gate {
  max-width: 620px;
  margin: 12vh auto;
  padding: 30px;
  padding: 56px 28px;
  text-align: center;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.agent-auth-gate h2 {
  margin: 0;
  font-size: 1.2rem;
  color: var(--text-primary);
}

.agent-auth-gate p {
  margin: 0;
  color: var(--text-secondary);
  font-size: 0.9rem;
}

.agent-auth-actions {
  display: flex;
  gap: 12px;
  margin-top: 10px;
  flex-wrap: wrap;
  justify-content: center;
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
body.overlay-open {
  overflow: hidden;
}
@media (max-width: 720px) {
  .evidence-search-results button {
    grid-template-columns: 56px minmax(0, 1fr);
  }
  .evidence-search-results small {
    display: none;
  }
  .sidebar-panel {
    width: 100vw;
    max-width: 100vw;
  }
  .agent-composer .result-actions {
    flex-wrap: wrap;
  }
}
.upload-message {
  color: var(--ink);
  margin: 12px 0 0;
  overflow-wrap: anywhere;
}
.upload-error {
  color: var(--danger, #bc4747);
}
</style>
