-- Lifecycle diagnostics (read-only).
--
-- Purpose: manual operational checks for second-chat deadline backlog and
-- connection engagement locks that outlived their lifecycle. These queries are
-- not runtime application logic, are never run on metrics scrape, and must not
-- be turned into an automatic repair job: a non-empty result is evidence of a
-- delayed scheduler or a transactional defect that needs investigation.
--
-- Boundary semantics match the backend: a deadline is due when now() >= deadline.
-- Configuration values below mirror the backend defaults; adjust them to the
-- environment being analyzed (chat.second-chat.inactivity.*,
-- chat.second-chat.initial-silence.*).

-- 1. Due-but-unprocessed second-chat deadlines, by outcome type.
--    In steady state every count should be 0 or drain within one deadline-lane
--    run (scheduler.second-chat-deadline-job.fixed-delay, 10s in dev/prod).
with params as (
    select
        interval '10 minutes' as automatic_inactivity_after,
        interval '10 minutes' as initial_silence_after
)
select 'expired_pending_request:' || r.type as backlog, count(*) as due_rows,
       min(r.expires_at) as oldest_deadline
from second_chat_resolution_requests r
where r.status = 'PENDING' and r.expires_at <= now()
group by r.type
union all
select 'active_second_chat_absolute_timeout', count(*), min(c.timeout_at)
from chats c
where c.chat_type = 'SECOND_CHAT' and c.status = 'ACTIVE' and c.timeout_at <= now()
union all
select 'active_second_chat_initial_silence', count(*),
       min(c.conversation_started_at + p.initial_silence_after)
from chats c cross join params p
where c.chat_type = 'SECOND_CHAT' and c.status = 'ACTIVE'
  and c.last_message_at is null and c.conversation_started_at is not null
  and c.conversation_started_at + p.initial_silence_after <= now()
union all
select 'active_second_chat_automatic_inactivity', count(*),
       min(greatest(c.last_message_at, c.conversation_started_at) + p.automatic_inactivity_after)
from chats c cross join params p
where c.chat_type = 'SECOND_CHAT' and c.status = 'ACTIVE'
  and c.last_message_sender_id is not null and c.conversation_started_at is not null
  and greatest(c.last_message_at, c.conversation_started_at) + p.automatic_inactivity_after <= now();

-- 2. Connection engagement locks that should already have been released.
--    Terminal second-chat transitions delete the connection's locks in the same
--    transaction, so a lock attached to a CLOSED connection or to a terminal
--    second chat indicates a missed release. Returns identifiers for manual
--    investigation only; do not export the result outside the operational database.
select l.engagement_id as connection_id,
       count(*) as lock_rows,
       min(l.created_at) as oldest_lock,
       cn.state as connection_state,
       c.status as second_chat_status,
       c.ended_at
from active_engagement_locks l
join connections cn on cn.id = l.engagement_id
left join chats c on c.connection_id = cn.id and c.chat_type = 'SECOND_CHAT'
where l.engagement_type = 'CONNECTION'
  and (cn.state = 'CLOSED' or c.status in ('FINISHED', 'EXPIRED', 'ABANDONED', 'CLOSED'))
group by l.engagement_id, cn.state, c.status, c.ended_at
order by min(l.created_at);
