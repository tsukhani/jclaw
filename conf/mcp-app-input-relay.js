/*
 * Put first in every MCP Apps view page JClaw serves (mcp.McpAppPage sends what follows this comment), and run as a
 * view's page would by frontend/test/chat-scroll-app-view.test.ts.
 *
 * Tells the chat the reader's mouse is over this view (JF-235). A wheel here goes to the view's document, and the chat
 * sees only the scroll it chains to the message list, which during a reply it would take for a layout change and pull
 * back. The chat page hears nothing while the mouse is in a view, so the view tells it. A move comes long before a
 * wheel; a wheel is posted too, for a view that appeared under a resting mouse. A touch is left out, as nothing would
 * tell the chat it ended. Captured, so nothing in the page can stop either event first. `parent` is read once, before
 * the page's own scripts can replace it.
 *
 * Passive, as a wheel waits on a listener that is not. Measured in Chromium 159 over a sandboxed view whose main thread
 * ran 50 ms tasks, the list's scroll came 26 ms after the wheel at p50 with a blocking listener, 11 ms with a passive
 * one (200 ms tasks: 60 ms and 9 ms). Under a resting mouse, a passive listener's message still came before the scroll
 * it chained for 19 of 20 wheels over an idle view; over the busy one it came after for 20 of 20, so there the first
 * wheel during a reply is pulled back once.
 */
(function (parent) {
  function post() { parent.postMessage({ jclaw: 'pointer' }, '*') }
  addEventListener('pointermove', function (e) { if (e.pointerType === 'mouse') post() }, { capture: true, passive: true })
  addEventListener('wheel', post, { capture: true, passive: true })
})(parent)
