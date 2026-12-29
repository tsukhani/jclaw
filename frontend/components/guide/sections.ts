/**
 * Registry of in-app User Guide sections.
 *
 * Each entry pairs section metadata (id, title, icon) with the raw
 * markdown content of `docs/user-guide/<id>.md`. The .md files are the
 * single source of truth for operator-facing copy; this file does the
 * presentation plumbing (TOC grouping and order, icon mapping).
 *
 * Adding a new section:
 *
 *   1. Write `docs/user-guide/<id>.md`, named after the section's `id`, which `llms.txt` links it by.
 *      `test/guide-length.test.ts` holds its limits.
 *   2. Import its `?raw` content here and add a `GuideSection` entry to a group.
 *   3. List it in `docs/user-guide/llms.txt` at the same position; `test/llms-txt.test.ts` fails until you do.
 *      `pages/guide.vue` iterates the groups; no other plumbing.
 *
 * The `id` field is the URL-fragment prefix every anchor in that section
 * gets namespaced with (e.g. `id: 'subagents'` + `## Spawn modes` →
 * `#subagents-spawn-modes`). Operator bookmarks point at ids and anchors, so
 * one that goes away gets an entry in `moved-anchors.ts`.
 */
import {
  AdjustmentsHorizontalIcon,
  ArrowsRightLeftIcon,
  BellAlertIcon,
  BoltIcon,
  BookOpenIcon,
  ChartBarIcon,
  ChatBubbleLeftRightIcon,
  ChatBubbleOvalLeftEllipsisIcon,
  CircleStackIcon,
  ClipboardDocumentCheckIcon,
  CodeBracketIcon,
  Cog6ToothIcon,
  CommandLineIcon,
  CpuChipIcon,
  GlobeAltIcon,
  LinkIcon,
  PhotoIcon,
  PuzzlePieceIcon,
  RectangleStackIcon,
  ServerStackIcon,
  ShieldCheckIcon,
  Squares2X2Icon,
  WrenchScrewdriverIcon,
} from '@heroicons/vue/24/outline'
import { BotMessageSquare, UsersRound } from '@lucide/vue'
import type { Component } from 'vue'

// Vite's `?raw` query returns the file's contents as a string at build
// time. The .md files ship inside the SPA bundle, so the guide page
// hits no /api endpoints to render.
import gettingStartedMd from '../../../docs/user-guide/getting-started.md?raw'
import chatMd from '../../../docs/user-guide/chat.md?raw'
import slashCommandsMd from '../../../docs/user-guide/slash-commands.md?raw'
import promptsMd from '../../../docs/user-guide/prompts.md?raw'
import conversationsMd from '../../../docs/user-guide/conversations.md?raw'
import channelsMd from '../../../docs/user-guide/channels.md?raw'
import agentsMd from '../../../docs/user-guide/agents.md?raw'
import memoryMd from '../../../docs/user-guide/memory.md?raw'
import skillsMd from '../../../docs/user-guide/skills.md?raw'
import toolsMd from '../../../docs/user-guide/tools.md?raw'
import mcpServersMd from '../../../docs/user-guide/mcp-servers.md?raw'
import appsMd from '../../../docs/user-guide/apps.md?raw'
import subagentsTasksRemindersMd from '../../../docs/user-guide/subagents-tasks-reminders.md?raw'
import subagentsMd from '../../../docs/user-guide/subagents.md?raw'
import codingRunsMd from '../../../docs/user-guide/coding-runs.md?raw'
import tasksMd from '../../../docs/user-guide/tasks.md?raw'
import remindersMd from '../../../docs/user-guide/reminders.md?raw'
import scrapesMd from '../../../docs/user-guide/scrapes.md?raw'
import settingsMd from '../../../docs/user-guide/settings.md?raw'
import settingsDatabaseMd from '../../../docs/user-guide/settings-database.md?raw'
import settingsProvidersMd from '../../../docs/user-guide/settings-providers.md?raw'
import settingsMediaMd from '../../../docs/user-guide/settings-media.md?raw'
import settingsAgentsMd from '../../../docs/user-guide/settings-agents.md?raw'
import settingsSecurityMd from '../../../docs/user-guide/settings-security.md?raw'
import logsAndDashboardMd from '../../../docs/user-guide/logs-and-dashboard.md?raw'

export interface GuideSection {
  /** URL-fragment-prefix and stable identifier. Lowercase kebab. */
  id: string
  /** The section's h1 heading, and its TOC label unless `navTitle` is set. */
  title: string
  /** Shorter TOC label, where the group's own label already says the rest. */
  navTitle?: string
  /** Icon ref shown in the TOC next to the title. */
  icon: Component
  /** Raw markdown content of the section's `.md` file. */
  content: string
}

export interface GuideGroup {
  label: string
  sections: GuideSection[]
}

export const guideGroups: GuideGroup[] = [
  {
    label: 'Start',
    sections: [
      { id: 'getting-started', title: 'Getting Started', icon: BookOpenIcon, content: gettingStartedMd },
    ],
  },
  {
    label: 'Chat',
    sections: [
      { id: 'chat', title: 'Chat', icon: ChatBubbleOvalLeftEllipsisIcon, content: chatMd },
      { id: 'slash-commands', title: 'Slash Commands', icon: CommandLineIcon, content: slashCommandsMd },
      { id: 'prompts', title: 'Prompts', icon: RectangleStackIcon, content: promptsMd },
      { id: 'conversations', title: 'Conversations', icon: ChatBubbleLeftRightIcon, content: conversationsMd },
      { id: 'channels', title: 'Channels', icon: LinkIcon, content: channelsMd },
    ],
  },
  {
    label: 'Agents',
    sections: [
      { id: 'agents', title: 'Agents', icon: BotMessageSquare, content: agentsMd },
      { id: 'memory', title: 'Memories', icon: CircleStackIcon, content: memoryMd },
      { id: 'skills', title: 'Skills', icon: BoltIcon, content: skillsMd },
      { id: 'tools', title: 'Tools', icon: WrenchScrewdriverIcon, content: toolsMd },
      { id: 'mcp-servers', title: 'MCP Servers', icon: PuzzlePieceIcon, content: mcpServersMd },
      { id: 'apps', title: 'Apps', icon: Squares2X2Icon, content: appsMd },
    ],
  },
  {
    label: 'Work in the background',
    sections: [
      { id: 'subagents-tasks-reminders', title: 'Subagents, Tasks, or Reminders?', navTitle: 'Which one to use?', icon: ArrowsRightLeftIcon, content: subagentsTasksRemindersMd },
      { id: 'subagents', title: 'Subagents', icon: UsersRound, content: subagentsMd },
      { id: 'coding-runs', title: 'Coding Runs', icon: CodeBracketIcon, content: codingRunsMd },
      { id: 'tasks', title: 'Tasks', icon: ClipboardDocumentCheckIcon, content: tasksMd },
      { id: 'reminders', title: 'Reminders', icon: BellAlertIcon, content: remindersMd },
      { id: 'scrapes', title: 'Scrapes', icon: GlobeAltIcon, content: scrapesMd },
    ],
  },
  {
    label: 'Settings',
    sections: [
      { id: 'settings', title: 'Settings', navTitle: 'System', icon: Cog6ToothIcon, content: settingsMd },
      { id: 'settings-database', title: 'Settings: Database & Maintenance', navTitle: 'Database & Maintenance', icon: ServerStackIcon, content: settingsDatabaseMd },
      { id: 'settings-providers', title: 'Settings: Providers', navTitle: 'Providers', icon: CpuChipIcon, content: settingsProvidersMd },
      { id: 'settings-media', title: 'Settings: Audio, Image & Video', navTitle: 'Audio, Image & Video', icon: PhotoIcon, content: settingsMediaMd },
      { id: 'settings-agents', title: 'Settings: Agents & Automation', navTitle: 'Agents & Automation', icon: AdjustmentsHorizontalIcon, content: settingsAgentsMd },
      { id: 'settings-security', title: 'Settings: Memory & Security', navTitle: 'Memory & Security', icon: ShieldCheckIcon, content: settingsSecurityMd },
    ],
  },
  {
    label: 'Check on JClaw',
    sections: [
      { id: 'logs-and-dashboard', title: 'Logs & Dashboard', icon: ChartBarIcon, content: logsAndDashboardMd },
    ],
  },
]

/** Every section in TOC order. */
export const sections: GuideSection[] = guideGroups.flatMap(g => g.sections)
