<script setup lang="ts">
import { CheckIcon, ChevronUpIcon, PencilIcon, XMarkIcon } from '@heroicons/vue/24/outline'
import SettingsConfigField from './SettingsConfigField.vue'

const { configValue, saveField } = useSettingsConfig()

// Chat config
const chatMaxToolRounds = computed(() => configValue('chat.maxToolRounds', '100'))
const chatMaxContextMessages = computed(() => configValue('chat.maxContextMessages', '1000'))

// Advanced context-management knobs — collapsed by default in the Chat panel.
// All are runtime-tunable via ConfigService side-effects (no restart).
// Defaults mirror the Java-side fallbacks: SessionCompactor for the compaction
// rows, ContextWindowManager.DEFAULT_SAFETY_MULTIPLIER for the jtokkit knob.
const compactionReserveTokens = computed(() => configValue('chat.compactionReserveTokens', '15000'))
const jtokkitSafetyMultiplier = computed(() => configValue('jtokkit.safetyMultiplier.unmatched', '1.4'))

const showAdvancedChat = ref(false)

const editingChatField = ref<string | null>(null)
const chatFieldEdit = ref('')

const { saveError, attempt } = useSaveAttempt()

async function saveChatField(configKey: string, value: string) {
  if (await attempt(() => saveField(configKey, value))) editingChatField.value = null
}
</script>

<template>
  <!-- Chat Settings -->
  <div class="mb-6 space-y-4">
    <h2 class="text-sm font-medium text-fg-muted">
      Chat
    </h2>
    <p class="text-xs text-fg-muted">
      Configure chat behavior limits.
    </p>
    <div class="bg-surface-elevated border border-border">
      <div class="divide-y divide-border">
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
            maxToolRounds
            <InfoTip
              label="About maxToolRounds"
              content-class="w-56 font-mono"
            >
              Max tool calls the agent can make per turn. Once reached, it must give a final answer without calling more tools.
            </InfoTip>
          </span>
          <template v-if="editingChatField === 'maxToolRounds'">
            <input
              v-model="chatFieldEdit"
              type="number"
              min="1"
              max="500"
              aria-label="Max tool rounds"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveChatField('chat.maxToolRounds', chatFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingChatField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ chatMaxToolRounds }} rounds</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingChatField = 'maxToolRounds'; chatFieldEdit = chatMaxToolRounds"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
            maxContextMessages
            <InfoTip
              label="About maxContextMessages"
              content-class="w-64 font-mono"
            >
              How many recent messages are sent with each LLM request. Each tool call and each tool result counts as one message. Once a chat has more, its oldest messages are summarized, or dropped if "Summarize instead of dropping messages" is off. A low limit summarizes often.
            </InfoTip>
          </span>
          <template v-if="editingChatField === 'maxContextMessages'">
            <input
              v-model="chatFieldEdit"
              type="number"
              min="1"
              max="5000"
              aria-label="Max context messages"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveChatField('chat.maxContextMessages', chatFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingChatField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ chatMaxContextMessages }} messages</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingChatField = 'maxContextMessages'; chatFieldEdit = chatMaxContextMessages"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
      </div>
      <ApiErrorAlert
        :error="saveError"
        class="px-4 py-2.5 border-t border-border"
      />
    </div>

    <!-- Fallbacks are the backend's shipped values: SessionCompactor, ToolResultPruner. -->
    <div class="bg-surface-elevated border border-border">
      <div class="px-4 py-2.5 text-xs text-fg-muted border-b border-border">
        <span class="font-medium">Context savings</span>
      </div>
      <div class="divide-y divide-border">
        <SettingsConfigField
          config-key="chat.compaction.triggerPercent"
          label="Summarize at (% of free context)"
          kind="number"
          fallback="50"
          :min="0"
          :max="100"
          label-width="w-80"
          tip="Summarizes the older part of a chat once its history fills this share of the context left after the agent's instructions and tool descriptions. 0 turns this limit off. Default: 50."
        />
        <SettingsConfigField
          config-key="chat.compaction.triggerTokens"
          label="…but no later than (tokens)"
          kind="number"
          fallback="150000"
          :min="0"
          label-width="w-80"
          tip="Summarizes at this many tokens if that comes first, because answers get worse long before a large window fills. 0 turns this limit off. With both at 0, chats are summarized only near the model's limit. Default: 150000."
        />
        <SettingsConfigField
          config-key="chat.compaction.onRowLimit"
          label="Summarize instead of dropping messages"
          kind="boolean"
          fallback="true"
          label-width="w-80"
          tip="When a chat has more messages than maxContextMessages, its oldest messages are summarized. Off, they are dropped and the agent no longer sees them. Default: on."
        />
        <SettingsConfigField
          config-key="chat.pruneToolResultsEveryTurns"
          label="Trim tool results every (turns)"
          kind="number"
          fallback="1"
          :min="1"
          label-width="w-80"
          tip="Long tool results from earlier turns are shortened to a note the agent can open again. 1 shortens them each turn. Recommended: 5 once your provider's cache holds across turns."
        />
        <SettingsConfigField
          config-key="chat.compaction.summaryBudgetPercent"
          label="Merge summaries past (% of the summary point)"
          kind="number"
          fallback="15"
          :min="1"
          :max="100"
          label-width="w-80"
          tip="Each summary is kept as written, and the agent reads them all, oldest first. When together they pass this percent of the size at which a summary is made, the oldest are merged into one. The merge keeps their goals, constraints and facts word for word and shortens the rest. 1 to 100. Default: 15."
        />
        <SettingsConfigField
          config-key="chat.compaction.summaryBudgetTokens"
          label="…or past a fixed size (tokens)"
          kind="number"
          fallback=""
          :min="1000"
          label-width="w-80"
          tip="Set, the summaries are merged past this many tokens whatever the model, in place of the percent above. Leave it empty to follow the percent. At least 1000."
        />
        <SettingsConfigField
          config-key="chat.compaction.factsBudgetPercent"
          label="Goals and facts may fill (% of that budget)"
          kind="number"
          fallback="50"
          :min="0"
          :max="100"
          label-width="w-80"
          tip="A merge keeps every goal, constraint and fact word for word. Once they fill more than this percent of the merge budget, a merge drops the identifiers and facts a later one replaces, such as an old file path. Goals, constraints and what you said about people are never dropped, and with compaction.checkSummary on each drop is checked first. 0 never drops any. 0 to 100. Default: 50."
        />
        <SettingsConfigField
          config-key="chat.compaction.factsCeilingPercent"
          label="…rewrite the merge past (% of that budget)"
          kind="number"
          fallback="100"
          :min="0"
          :max="100"
          label-width="w-80"
          tip="If the goals and facts still fill more than this percent of the merge budget once the replaced ones are dropped, the merge is rewritten whole, no longer word for word, so the summary keeps a bounded size. The original messages stay searchable. 0 never rewrites: a very long chat's summary then keeps growing, and one larger than the model's context window stops the chat until /reset. 0 to 100. Default: 100."
        />
        <SettingsConfigField
          config-key="chat.compaction.toolResultChars"
          label="Tool results in a catch-up (characters)"
          kind="number"
          fallback="600"
          :min="0"
          label-width="w-80"
          tip="When older messages are summarized from a copy of the chat, as a long catch-up is, each tool result in the copy is cut to this many characters with its full length noted, and long tool-call arguments are cut the same way. Your messages and the agent's replies are sent whole. 0 sends only the length. Default: 600."
        />
      </div>
    </div>

    <div class="bg-surface-elevated border border-border">
      <div class="px-4 py-2.5 text-xs text-fg-muted border-b border-border">
        <span class="font-medium">Visuals</span>
      </div>
      <div class="divide-y divide-border">
        <SettingsConfigField
          config-key="visual.enabled"
          label="Draw visuals in chat"
          kind="boolean"
          fallback="true"
          label-width="w-80"
          tip="Charts, stepped diagrams and parameter sliders the model writes as a visual block are drawn in the chat, and the model is told it can write them. Off, the block shows as JSON and the model is not told. Default: on."
        />
      </div>
    </div>

    <!-- Fallback is SideThreads.DEFAULT_LIMIT; ConfigService refuses anything outside 1 to SideThreads.MAX_LIMIT. -->
    <div class="bg-surface-elevated border border-border">
      <div class="px-4 py-2.5 text-xs text-fg-muted border-b border-border">
        <span class="font-medium">Side questions</span>
      </div>
      <div class="divide-y divide-border">
        <SettingsConfigField
          config-key="chat.btw.threadLimit"
          label="Side answers kept per chat"
          kind="number"
          fallback="20"
          :min="1"
          :max="50"
          label-width="w-80"
          tip="/btw keeps this many of a chat's latest side questions and answers, and each new side question sees them. The oldest is dropped first. 1 to 50. Default: 20."
        />
      </div>
    </div>

    <!-- Advanced — context window & compaction. Collapsed by default; these
         knobs trade off conversational continuity against context-budget
         safety, and the defaults are deliberately conservative. Surface them
         because models outside OpenAI's families (Kimi, DeepSeek, Gemma, Qwen,
         GLM, Mistral, Llama) have systematic tokenizer-bias gaps the safety
         multiplier compensates for; the compaction rows tune when a summary
         fires and how much of the chat it keeps as it is. -->
    <div class="bg-surface-elevated border border-border">
      <button
        class="w-full px-4 py-2.5 flex items-center gap-2 text-xs text-fg-muted hover:text-fg-strong transition-colors"
        :aria-expanded="showAdvancedChat"
        @click="showAdvancedChat = !showAdvancedChat"
      >
        <ChevronUpIcon
          class="w-3.5 h-3.5 transition-transform"
          :class="{ 'rotate-180': !showAdvancedChat }"
          aria-hidden="true"
        />
        <span class="font-medium">Advanced — context window & compaction</span>
      </button>
      <div
        v-if="showAdvancedChat"
        class="divide-y divide-border border-t border-border"
      >
        <!-- chat.compactionReserveTokens -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-72 max-sm:w-full shrink-0 flex items-center gap-1.5">
            compactionReserveTokens
            <InfoTip
              label="About compactionReserveTokens"
              content-class="w-72 font-mono"
            >
              Tokens reserved at the end of the context window for the assistant reply. Auto-compaction triggers when the next prompt would exceed contextWindow minus this reserve, or when it reaches the "Summarize at" or "…but no later than" limit, whichever comes first. Larger reserve = compaction fires sooner.
            </InfoTip>
          </span>
          <template v-if="editingChatField === 'compactionReserveTokens'">
            <input
              v-model="chatFieldEdit"
              type="number"
              min="1000"
              max="100000"
              step="1000"
              aria-label="Compaction reserve tokens"
              class="w-28 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveChatField('chat.compactionReserveTokens', chatFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingChatField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ compactionReserveTokens }} tokens</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingChatField = 'compactionReserveTokens'; chatFieldEdit = compactionReserveTokens"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
        <SettingsConfigField
          config-key="chat.compaction.keepPercent"
          label="compaction.keepPercent"
          kind="number"
          fallback="30"
          :min="0"
          :max="100"
          label-width="w-72"
          tip="When a summary is made, the newest messages stay as they are, up to this percent of the size at which a summary is due, and always your latest message. 0 keeps only your latest message and what follows it. Default: 30."
        />
        <SettingsConfigField
          config-key="chat.compaction.minSummaryTokens"
          label="compaction.minSummaryTokens"
          kind="number"
          fallback="2000"
          :min="0"
          label-width="w-72"
          tip="A summary is made only when the messages before the ones kept come to at least this many tokens. Default: 2000."
        />
        <SettingsConfigField
          config-key="chat.compaction.forcedKeepPercent"
          label="compaction.forcedKeepPercent"
          kind="number"
          fallback="10"
          :min="0"
          :max="100"
          label-width="w-72"
          tip="As compaction.keepPercent, for /compact. Default: 10."
        />
        <SettingsConfigField
          config-key="chat.compaction.forcedMinSummaryTokens"
          label="compaction.forcedMinSummaryTokens"
          kind="number"
          fallback="200"
          :min="0"
          label-width="w-72"
          tip="As compaction.minSummaryTokens, for /compact. Default: 200."
        />
        <SettingsConfigField
          config-key="chat.compaction.verbatimUserTokens"
          label="compaction.verbatimUserTokens"
          kind="number"
          fallback="5000"
          :min="0"
          label-width="w-72"
          tip="Beside the summary, the agent also reads your newest summarized messages word for word, up to this many tokens and at most a twentieth of the model's context window. Only chats you alone read get this: Chat, voice, and your own Telegram or Slack direct messages. 0 turns it off. Default: 5000."
        />
        <SettingsConfigField
          config-key="chat.compaction.checkSummary"
          label="compaction.checkSummary"
          kind="boolean"
          fallback="false"
          label-width="w-72"
          tip="On, each new summary, and each merge of summaries, is sent back to the model with what it covers, and anything it left out or applied to the wrong person is added before it is stored. One more model call each, in every chat. Default: off."
        />
        <SettingsConfigField
          config-key="chat.userMessagePreviewPercent"
          label="userMessagePreviewPercent"
          kind="number"
          fallback="10"
          :min="0"
          :max="100"
          label-width="w-72"
          tip="A message you sent in an earlier turn that is larger than this percent of the model's context window, never less than 2,000 tokens, reaches the model as its first 2,000 and last 1,000 characters, with a handle the agent can use to read it whole. The stored message is not changed. 0 sends every message whole. Default: 10."
        />
        <!-- jtokkit.safetyMultiplier.unmatched -->
        <div class="px-4 py-2.5 flex max-sm:flex-wrap items-center gap-3">
          <span class="text-xs font-mono text-fg-muted w-72 max-sm:w-full shrink-0 flex items-center gap-1.5">
            jtokkit safety multiplier
            <InfoTip
              label="About jtokkit safety multiplier"
              content-class="w-72 font-mono"
            >
              Multiplier applied to jtokkit's token estimate when the model uses a fallback encoding (models such as Kimi, DeepSeek, Gemma, Qwen, GLM). Higher = trim/compact earlier, safer. Lower = closer to raw estimate, more provider-rejection risk. OpenAI-family models use 1.0 regardless. Takes a number from 1.0 to 2.5.
            </InfoTip>
          </span>
          <template v-if="editingChatField === 'jtokkitSafetyMultiplier'">
            <input
              v-model="chatFieldEdit"
              type="number"
              min="1.0"
              max="2.5"
              step="0.1"
              aria-label="jtokkit safety multiplier"
              class="w-24 px-2 py-1 bg-muted border border-input text-sm text-fg-strong font-mono focus:outline-hidden"
            >
            <button
              class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
              title="Save"
              @click="saveChatField('jtokkit.safetyMultiplier.unmatched', chatFieldEdit)"
            >
              <CheckIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Cancel"
              @click="editingChatField = null"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
          <template v-else>
            <span class="flex-1 text-sm text-fg-primary font-mono">{{ jtokkitSafetyMultiplier }}×</span>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Edit"
              @click="editingChatField = 'jtokkitSafetyMultiplier'; chatFieldEdit = jtokkitSafetyMultiplier"
            >
              <PencilIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </template>
        </div>
      </div>
    </div>
  </div>
</template>
