-- The large rehearsal's history (JF-898), written on v1.0.37's schema. It runs on the oldest release GitHub still
-- lists (JF-1039), so a release that renames or drops a column it writes must change it. The conversations and
-- messages are the data that reproduced JF-892: 4,000 conversations of the main agent, one in five Telegram, and
-- 400,000 messages of the sizes real turns store, one user row in 2,000 opening with the quoted reply JF-892's
-- backfill scanned for. The other tables hold what a long-used install gathers beside them, in the proportions of one
-- measured on 2026-12-08 (115,000 messages beside 761,000 compression metrics, 234,000 events and 97,000 latency
-- samples), scaled to these messages. Every time is within the last 5 days, inside each retention window, so no
-- cleanup finds a row old enough to sweep.

INSERT INTO CONVERSATION (ID, CREATED_AT, UPDATED_AT, CHANNEL_TYPE, MESSAGE_COUNT, PINNED, READ_OUTSIDE_CONTENT, STARRED,
                          AGENT_ID, PEER_ID, PREVIEW)
SELECT 1000000 + X, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP,
       CASE WHEN MOD(X, 5) = 0 THEN 'telegram' ELSE 'web' END, 100, FALSE, FALSE, FALSE, MAIN.ID,
       CASE WHEN MOD(X, 5) = 0 THEN 'peer' || X ELSE NULL END, 'Seeded conversation ' || X
FROM SYSTEM_RANGE(1, 4000) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

INSERT INTO MESSAGE (ID, CONTENT, CREATED_AT, ROLE, TRUNCATED, USAGE_JSON, TOOL_CALLS, CONVERSATION_ID)
SELECT 1000000 + X,
       CASE MOD(X, 4)
         WHEN 0 THEN CASE WHEN MOD(X, 2000) = 0 THEN '[Replying to the bot: earlier text] ' ELSE '' END
                     || REPEAT('please look at this ', 15) || X
         WHEN 1 THEN REPEAT('Let me check that for you. ', 10)
         WHEN 2 THEN REPEAT('<div>fetched page text with plenty of words</div> ', 120)
         ELSE REPEAT('Here is what I found after reading the page. ', 33) END,
       DATEADD('SECOND', X - 400001, CURRENT_TIMESTAMP),
       CASE MOD(X, 4) WHEN 0 THEN 'user' WHEN 2 THEN 'tool' ELSE 'assistant' END,
       FALSE,
       CASE WHEN MOD(X, 4) IN (1, 3) THEN '{"promptTokens":1200,"completionTokens":240}' ELSE NULL END,
       CASE WHEN MOD(X, 4) = 1 THEN '[{"id":"call_' || X || '","name":"web_fetch","arguments":"{}"}]' ELSE NULL END,
       1000001 + MOD((X - 1) / 100, 4000)
FROM SYSTEM_RANGE(1, 400000);

INSERT INTO EVENT_LOG (ID, AGENT_ID, CATEGORY, CHANNEL, CREATED_AT, DETAILS, LEVEL, MESSAGE, TIMESTAMP)
SELECT 1000000 + X, CASE WHEN MOD(X, 3) = 0 THEN NULL ELSE CAST(MAIN.ID AS VARCHAR) END,
       CASE WHEN MOD(X, 100) < 63 THEN 'tool' WHEN MOD(X, 100) < 75 THEN 'llm' WHEN MOD(X, 100) < 80 THEN 'search'
            WHEN MOD(X, 100) < 83 THEN 'MCP_TOOL_INVOKE' WHEN MOD(X, 100) < 86 THEN 'task'
            WHEN MOD(X, 100) < 89 THEN 'router' ELSE 'channel' END,
       CASE WHEN MOD(X, 5) = 0 THEN 'telegram' ELSE 'web' END,
       DATEADD('MILLISECOND', (X - 800001) * 500, CURRENT_TIMESTAMP),
       REPEAT('detail of the call ', 7) || X,
       CASE WHEN MOD(X, 500) = 1 THEN 'ERROR' WHEN MOD(X, 50) = 0 THEN 'WARN' ELSE 'INFO' END,
       'Seeded event ' || X || ': ' || REPEAT('what happened ', 8),
       DATEADD('MILLISECOND', (X - 800001) * 500, CURRENT_TIMESTAMP)
FROM SYSTEM_RANGE(1, 800000) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

INSERT INTO COMPRESSION_METRICS (ID, AGENT_ID, ALGORITHM, CCR_HIT, CHANNEL, CONTENT_TYPE, CREATED_AT, KIND, MODEL_ID,
                                 RESULT_HASH, TOKENS_AFTER, TOKENS_BEFORE, TOOL_NAME)
SELECT 1000000 + X, CAST(MAIN.ID AS VARCHAR),
       CASE WHEN MOD(X, 1000) < 8 THEN 'ccr' WHEN MOD(X, 1000) = 8 THEN NULL
            WHEN MOD(X, 100) < 91 THEN 'json-smartcrush' WHEN MOD(X, 100) < 98 THEN 'text-statistical'
            ELSE 'code-structural' END,
       FALSE, CASE WHEN MOD(X, 5) = 0 THEN 'telegram' ELSE 'web' END,
       CASE WHEN MOD(X, 1000) < 8 THEN NULL WHEN MOD(X, 1000) = 8 THEN 'JSON'
            WHEN MOD(X, 100) < 91 THEN 'JSON' WHEN MOD(X, 100) < 98 THEN 'TEXT' ELSE 'CODE' END,
       DATEADD('MILLISECOND', (X - 2600001) * 150, CURRENT_TIMESTAMP),
       CASE WHEN MOD(X, 1000) < 8 THEN 'CCR_RETRIEVAL' WHEN MOD(X, 1000) = 8 THEN 'INFLATION_GUARD' ELSE 'COMPRESSION' END,
       'rehearsal/rehearsal-model',
       -- Results repeat, as live ones do (10,674 hashes over 761,074 rows), from a pool that moves on every 10 hours or
       -- so, and a retrieval that missed keeps none: about 45 metrics to a rollup group, where the live install has 38.
       CASE WHEN MOD(X, 1000) < 8 OR MOD(X, 5) = 1 THEN NULL
            ELSE RIGHT('000000000000000' || (MOD(X, 600) + 600 * (X / 240000)), 16) END,
       400 + MOD(X, 300), 1200 + MOD(X, 900), 'web_fetch'
FROM SYSTEM_RANGE(1, 2600000) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

INSERT INTO LATENCY_METRICS (ID, AGENT_ID, CHANNEL, CREATED_AT, LATENCY_MS, SEGMENT)
SELECT 1000000 + X, CAST(MAIN.ID AS VARCHAR), CASE WHEN MOD(X, 5) = 0 THEN 'telegram' ELSE 'web' END,
       DATEADD('MILLISECOND', (X - 340001) * 1000, CURRENT_TIMESTAMP), MOD(X * 37, 5000),
       CASE WHEN MOD(X, 100) < 73 THEN 'dispatcher_wait' WHEN MOD(X, 100) < 87 THEN 'llm_total_duration'
            WHEN MOD(X, 100) < 89 THEN 'prologue' WHEN MOD(X, 100) < 91 THEN 'prologue_conv'
            WHEN MOD(X, 100) < 93 THEN 'prologue_assemble' WHEN MOD(X, 100) < 95 THEN 'prologue_tools'
            WHEN MOD(X, 100) < 97 THEN 'prologue_prompt' ELSE 'total' END
FROM SYSTEM_RANGE(1, 340000) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

-- The hourly rollup of exactly these metrics, as a live install keeps it: CompressionMetrics.reconcileRollup rebuilds
-- the whole rollup at start whenever its events and the metrics' count differ, which no live install showed. Keys
-- follow CompressionRollup.groupKey: the hour's epoch second, then each field as its length, a colon and the value.
INSERT INTO COMPRESSION_ROLLUPS (ROLLUP_KEY, HOUR_START, KIND, AGENT_ID, CHANNEL, CONTENT_TYPE, ALGORITHM, TOOL_NAME,
                                 RESULT_HASH, CCR_HIT, EVENTS, TOKENS_BEFORE, TOKENS_AFTER)
SELECT CAST(EXTRACT(EPOCH FROM HOUR_START) AS BIGINT)
           || '|' || LENGTH(KIND) || ':' || KIND
           || '|' || COALESCE(LENGTH(AGENT_ID) || ':' || AGENT_ID, '~')
           || '|' || COALESCE(LENGTH(CHANNEL) || ':' || CHANNEL, '~')
           || '|' || COALESCE(LENGTH(CONTENT_TYPE) || ':' || CONTENT_TYPE, '~')
           || '|' || COALESCE(LENGTH(ALGORITHM) || ':' || ALGORITHM, '~')
           || '|' || COALESCE(LENGTH(TOOL_NAME) || ':' || TOOL_NAME, '~')
           || '|' || COALESCE(LENGTH(RESULT_HASH) || ':' || RESULT_HASH, '~')
           || '|' || CASE WHEN CCR_HIT IS NULL THEN '~' WHEN CCR_HIT THEN '4:true' ELSE '5:false' END,
       HOUR_START, KIND, AGENT_ID, CHANNEL, CONTENT_TYPE, ALGORITHM, TOOL_NAME, RESULT_HASH, CCR_HIT, EVENTS,
       TOKENS_BEFORE, TOKENS_AFTER
FROM (SELECT DATE_TRUNC('HOUR', CREATED_AT) AS HOUR_START, CAST(KIND AS VARCHAR) AS KIND, AGENT_ID, CHANNEL,
             CONTENT_TYPE, ALGORITHM, TOOL_NAME, RESULT_HASH, CCR_HIT, COUNT(*) AS EVENTS,
             SUM(TOKENS_BEFORE) AS TOKENS_BEFORE, SUM(TOKENS_AFTER) AS TOKENS_AFTER
      FROM COMPRESSION_METRICS WHERE ID BETWEEN 1000001 AND 3600000
      GROUP BY DATE_TRUNC('HOUR', CREATED_AT), KIND, AGENT_ID, CHANNEL, CONTENT_TYPE, ALGORITHM, TOOL_NAME,
               RESULT_HASH, CCR_HIT) G;

INSERT INTO MEMORY (ID, AGENT_ID, CATEGORY, CORROBORATION_COUNT, CREATED_AT, DERIVED, IMPORTANCE, TEXT, UPDATED_AT,
                    SOURCE_CHANNEL, SOURCE_CONVERSATION_ID)
SELECT 1000000 + X, MAIN.ID, 'fact', 0, DATEADD('SECOND', -X * 40, CURRENT_TIMESTAMP), FALSE, 0.5,
       'The operator prefers seeded fact number ' || X || ' to be remembered ' || REPEAT('for later turns ', 5),
       DATEADD('SECOND', -X * 40, CURRENT_TIMESTAMP), 'web', 1000001 + MOD(X, 4000)
FROM SYSTEM_RANGE(1, 8500) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

-- Finished one-off tasks, so the scheduler fires none of them.
INSERT INTO TASK (ID, AGENT_ID, CREATED_AT, UPDATED_AT, AUTO_DELETE_ON_COMPLETE, DELIVERY_SET_BY_OPERATOR, DESCRIPTION,
                  FAILED_OCCURRENCES, MAX_RETRIES, NAME, NO_AGENT, PAUSED, RETRY_COUNT, STATUS, TYPE)
SELECT 1000000 + X, MAIN.ID, DATEADD('HOUR', -MOD(X, 100), CURRENT_TIMESTAMP),
       DATEADD('HOUR', -MOD(X, 100), CURRENT_TIMESTAMP), FALSE, FALSE, 'Seeded task ' || X || ' for the rehearsal',
       0, 0, 'Seeded task ' || X, FALSE, FALSE, 0, 'COMPLETED', 'IMMEDIATE'
FROM SYSTEM_RANGE(1, 300) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

-- Ten runs a task, the most a task keeps.
INSERT INTO TASK_RUN (ID, TASK_ID, CREATED_AT, STARTED_AT, COMPLETED_AT, DURATION_MS, STATUS, DELIVERY_STATUS,
                      OUTPUT_SUMMARY)
SELECT 1000000 + X, 1000001 + MOD(X - 1, 300), DATEADD('MINUTE', -X, CURRENT_TIMESTAMP),
       DATEADD('MINUTE', -X, CURRENT_TIMESTAMP), DATEADD('SECOND', 42 - X * 60, CURRENT_TIMESTAMP), 42000,
       'COMPLETED', 'NOT_REQUESTED', REPEAT('The run found what it was asked for. ', 6)
FROM SYSTEM_RANGE(1, 3000);

INSERT INTO TASK_RUN_MESSAGE (ID, TASK_RUN_ID, CONTENT, CREATED_AT, ROLE, TRUNCATED, TURN_INDEX)
SELECT 1000000 + X, 1000001 + (X - 1) / 8,
       CASE MOD(X, 4) WHEN 1 THEN REPEAT('Do the seeded task. ', 10) WHEN 3 THEN REPEAT('<p>tool output</p> ', 60)
            ELSE REPEAT('Working through the task. ', 12) END,
       DATEADD('SECOND', -X, CURRENT_TIMESTAMP),
       CASE MOD(X, 4) WHEN 1 THEN 'USER' WHEN 3 THEN 'TOOL' ELSE 'ASSISTANT' END, FALSE, MOD(X - 1, 8)
FROM SYSTEM_RANGE(1, 24000);

INSERT INTO SESSION_COMPACTION (ID, CONVERSATION_ID, COMPACTED_AT, CREATED_AT, MODEL, SUMMARY, SUMMARY_TOKENS, TURN_COUNT)
SELECT 1000000 + X, 1000000 + X, DATEADD('HOUR', -MOD(X, 100), CURRENT_TIMESTAMP),
       DATEADD('HOUR', -MOD(X, 100), CURRENT_TIMESTAMP), 'rehearsal/rehearsal-model',
       REPEAT('So far the operator asked for pages to be read and summarized. ', 12), 200, 10
FROM SYSTEM_RANGE(1, 700);

INSERT INTO SUBAGENT_RUN (ID, CHILD_AGENT_ID, CHILD_CONVERSATION_ID, PARENT_AGENT_ID, PARENT_CONVERSATION_ID, STARTED_AT,
                          ENDED_AT, STATUS, YIELDED, LABEL, OUTCOME)
SELECT 1000000 + X, MAIN.ID, 1003000 + X, MAIN.ID, 1000000 + X, DATEADD('HOUR', -MOD(X, 100), CURRENT_TIMESTAMP),
       DATEADD('MINUTE', 3 - MOD(X, 100) * 60, CURRENT_TIMESTAMP), 'COMPLETED', FALSE, 'Seeded run ' || X,
       REPEAT('The subagent read the page and reported back. ', 4)
FROM SYSTEM_RANGE(1, 700) CROSS JOIN (SELECT MIN(ID) AS ID FROM AGENT WHERE NAME = 'main') MAIN;

-- Past the seeded ids, so the rows the upgraded release writes never collide with them.
ALTER SEQUENCE CONVERSATION_SEQ RESTART WITH 5000000;
ALTER SEQUENCE MESSAGE_SEQ RESTART WITH 5000000;
ALTER SEQUENCE EVENT_LOG_SEQ RESTART WITH 5000000;
ALTER SEQUENCE COMPRESSION_METRICS_SEQ RESTART WITH 5000000;
ALTER SEQUENCE LATENCY_METRICS_SEQ RESTART WITH 5000000;
ALTER SEQUENCE MEMORY_SEQ RESTART WITH 5000000;
ALTER SEQUENCE TASK_SEQ RESTART WITH 5000000;
ALTER SEQUENCE TASK_RUN_SEQ RESTART WITH 5000000;
ALTER SEQUENCE TASK_RUN_MESSAGE_SEQ RESTART WITH 5000000;
ALTER SEQUENCE SESSION_COMPACTION_SEQ RESTART WITH 5000000;
ALTER SEQUENCE SUBAGENT_RUN_SEQ RESTART WITH 5000000;
