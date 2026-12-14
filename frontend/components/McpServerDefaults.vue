<script setup lang="ts">
// How JClaw treats every MCP server that keeps failing to connect (JF-1063).
import SettingsConfigField from './settings/SettingsConfigField.vue'

// The row reads the settings config context, which only the Settings page provides otherwise.
const { asyncConfig } = useProvideSettingsConfig()
await asyncConfig
</script>

<template>
  <section
    class="mt-8 max-w-3xl space-y-4"
    data-testid="mcp-server-defaults"
  >
    <h2 class="text-sm font-medium text-fg-strong">
      Reconnects
    </h2>
    <p class="text-xs text-fg-muted">
      A server that fails to connect is tried again after 1 second, doubling to 30 seconds, for its first ten
      tries, then after 5, 15 and 60 minutes. Once it has failed the number of connects in a row set here, JClaw
      sends you an alert and turns the server off. Turn it back on once it is fixed.
    </p>
    <div class="bg-surface-elevated border border-border divide-y divide-border">
      <SettingsConfigField
        config-key="mcp.stopAfterFailedConnects"
        label="stopAfterFailedConnects"
        kind="number"
        fallback="20"
        :min="0"
        label-width="w-72"
        tip="Turn an MCP server off when this many of its connects fail in a row: about 8½ hours at the default of 20. The server is turned off once the alert reaches you, or at once when no alert destination is set; while an alert cannot be delivered, the server keeps trying. Turning it back on starts the count again. 0 never turns a server off."
      />
    </div>
  </section>
</template>
