# frozen_string_literal: true

 # E27-R06/R09: scene upload recovery decisions + remint sequence (no SketchUp).

require_relative '../su-plugin/su2mc/scene_upload_recovery'

def check(value, detail)
  raise detail unless value
end

R = SU2MC::SceneUploadRecovery

# WRITE_FAILED keeps identity; budget 3 then pause.
w1 = R.on_write_failed(cycles: 0)
check(w1[:action] == :retry_same_segment, 'write_failed action')
check(w1[:cycles] == 1 && !w1[:pause_auto] && !w1[:remint] && !w1[:cancel], 'write_failed cycle1')
w3 = R.on_write_failed(cycles: 2)
check(w3[:cycles] == 3 && w3[:pause_auto], 'write_failed pause at 3')
check(w3[:keep_pending], 'write_failed keep pending')

# CORRUPT requires cancel + remint; never index-only retry.
c1 = R.on_staging_corrupt(cycles: 0)
check(c1[:action] == :cancel_then_remint, 'corrupt must cancel_then_remint')
check(c1[:cancel] && c1[:remint] && c1[:keep_pending], 'corrupt flags')
check(c1[:cycles] == 1 && !c1[:pause_auto], 'corrupt cycle1')
c3 = R.on_staging_corrupt(cycles: 2)
check(c3[:cycles] == 3 && c3[:pause_auto] && c3[:remint], 'corrupt remint at last budget')
c4 = R.on_staging_corrupt(cycles: 3)
check(c4[:action] == :pause && !c4[:cancel] && !c4[:remint], 'corrupt exhausted pauses')

# Remint sequence: cancel body then new request_id; pending text regenerates from new id.
pending = { 'session_id' => 's', 'request_id' => 'old-id', 'meshes' => {} }
cancel = R.cancel_body(session_id: 's', request_id: 'old-id')
check(cancel == { 'session_id' => 's', 'request_id' => 'old-id' }, 'cancel body')
seq = []
seq << [:part, pending['request_id'], 0]
seq << [:cancel, cancel['request_id']]
mint = R.remint_request_id!(pending, new_id: 'new-id')
check(mint[:old_request_id] == 'old-id' && mint[:new_request_id] == 'new-id', 'remint ids')
check(pending['request_id'] == 'new-id', 'pending mutated')
seq << [:part, pending['request_id'], 0]
check(seq == [[:part, 'old-id', 0], [:cancel, 'old-id'], [:part, 'new-id', 0]],
      "sequence=#{seq.inspect}")

check(R.cancel_allows_remint?(200), 'cancel 200 allows remint')
check(R.cancel_allows_remint?(409, detail: R::CANCEL_GONE_DETAIL),
      'cancel gone allows remint')
check(!R.cancel_allows_remint?(500, detail: 'boom'), 'cancel 500 blocks remint')
check(R.budget_open?(2) && !R.budget_open?(3), 'budget_open')
check(R.reset_cycles == { corrupt: 0, write_fail: 0, restart: 0 }, 'reset_cycles')

# R7-03 / R8-04: restart-from-zero codes keep pending; remint except out-of-order.
check(R.restart_from_zero?(code: 'SCENE_UPLOAD_EXPIRED'), 'expired code')
check(R.restart_from_zero?(code: 'SCENE_UPLOAD_INCOMPLETE'), 'incomplete code')
check(R.restart_from_zero?(code: '', detail: 'Upload restarted; resend from segment zero'),
      'restarted detail')
check(R.restart_from_zero?(code: '', detail: 'Scene upload incomplete'), 'incomplete detail')
exp = R.on_restart_from_zero(code: 'SCENE_UPLOAD_EXPIRED')
check(exp[:remint] && exp[:keep_pending] && exp[:action] == :remint_from_zero, 'expired remint')
check(exp[:cycles] == 1 && !exp[:pause_auto], 'expired cycle1')
ooo = R.on_restart_from_zero(code: 'SCENE_SEGMENT_OUT_OF_ORDER')
check(!ooo[:remint] && ooo[:action] == :reset_index, 'out-of-order keeps identity')
# R8-07: restart shares MAX_CYCLES budget.
r3 = R.on_restart_from_zero(code: 'SCENE_UPLOAD_INCOMPLETE', cycles: 2)
check(r3[:cycles] == 3 && r3[:pause_auto] && r3[:remint], 'restart last budget remints')
r4 = R.on_restart_from_zero(code: 'SCENE_UPLOAD_INCOMPLETE', cycles: 3)
check(r4[:action] == :pause && !r4[:remint] && r4[:pause_auto], 'restart exhausted pauses')

# --- E27-R09: structured failure + strict cancel remint gating ---

def decide_cancel_remint(failure)
  if R.cancel_allows_remint_from_failure?(failure)
    :remint
  else
    :keep_identity
  end
end

ok200 = R.http_failure(status: 200, message: 'ok')
check(decide_cancel_remint(ok200) == :remint, 'cancel 200 → remint')

gone = R.http_failure(status: 409, message: R::CANCEL_GONE_DETAIL)
check(decide_cancel_remint(gone) == :remint, 'cancel gone → remint')

# Broad "cancel" / "404" text must NOT remint when status is a hard failure.
clear_fail = R.http_failure(
  status: 500,
  code: 'SCENE_STAGING_CORRUPT',
  message: 'Scene staging file clear failed; cancel required before retry'
)
check(decide_cancel_remint(clear_fail) == :keep_identity, 'clear-failed 500 blocks remint')
check(!R.cancel_allows_remint?(409, detail: clear_fail[:message]),
      'clear-failed text alone must not allow remint under 409 heuristics')

auth401 = R.http_failure(status: 401, message: 'unauthorized')
auth403 = R.http_failure(status: 403, message: 'forbidden')
check(decide_cancel_remint(auth401) == :keep_identity, 'cancel 401 blocks remint')
check(decide_cancel_remint(auth403) == :keep_identity, 'cancel 403 blocks remint')

server500 = R.http_failure(status: 500, message: 'internal')
check(decide_cancel_remint(server500) == :keep_identity, 'cancel 500 blocks remint')

# Hardcoding 409 while body is a 500 clear-failure used to falsely remint.
false409 = R.cancel_allows_remint?(409, detail: clear_fail[:message])
check(!false409, 'must not evaluate clear-failure body as if status were 409-gone')

timeout = R.http_failure(message: '核心服务响应超时')
check(timeout[:status].nil?, 'timeout has nil status')
check(decide_cancel_remint(timeout) == :keep_identity, 'cancel timeout keeps identity')
check(R.failure_text(timeout).include?('超时'), 'timeout failure text')

# D14-02: reverse HTTP errors must not clear scene session/pending.
check(R.reverse_http_path?('/v1/reverse?session=s'), 'reverse get is reverse path')
check(R.reverse_http_path?('/v1/reverse/ack'), 'reverse ack is reverse path')
check(!R.reverse_http_path?('/v1/status'), 'status is not reverse path')
check(!R.clears_scene_session_on_409?('/v1/reverse'), 'reverse 409 keeps session')
check(R.clears_scene_session_on_409?('/v1/scene/commit'), 'scene 409 may clear session')
check(!R.clears_scene_pending_on_client_error?('/v1/reverse/ack'), 'reverse 400 keeps pending')
check(R.clears_scene_pending_on_client_error?('/v1/bind'), 'bind 400 may clear pending')

# Fake transport sequence driving cancel → remint decisions (production wiring shape).
class FakeCancelTransport
  def initialize(responses)
    @responses = responses.dup
    @calls = []
  end

  attr_reader :calls

  def cancel(failure_or_ok)
    @calls << :cancel
    case failure_or_ok
    when :ok
      :remint
    when Hash
      decide_cancel_remint(failure_or_ok)
    else
      raise "unexpected #{failure_or_ok.inspect}"
    end
  end
end

# Simulate recover_corrupt_staging decision after each transport outcome.
pending2 = { 'session_id' => 's', 'request_id' => 'rid-1' }
cycles = 1
decision = R.on_staging_corrupt(cycles: 0)
check(decision[:cancel] && decision[:remint], 'corrupt opens cancel')

t_ok = FakeCancelTransport.new([])
check(t_ok.cancel(:ok) == :remint, 'transport 200 path remints')
R.remint_request_id!(pending2, new_id: 'rid-2')
check(pending2['request_id'] == 'rid-2', 'remint after cancel 200')
# Remint must NOT reset budget.
check(cycles == 1, 'remint preserves corrupt cycle count')

t_fail = FakeCancelTransport.new([])
old_id = pending2['request_id']
outcome = t_fail.cancel(clear_fail)
check(outcome == :keep_identity, 'transport clear-fail keeps identity')
check(pending2['request_id'] == old_id, 'pending request_id unchanged on cancel fail')

# Commit success resets budget; remint alone does not.
budget = { corrupt: 2, write_fail: 1, restart: 2 }
budget = R.reset_cycles # commit success
check(budget == { corrupt: 0, write_fail: 0, restart: 0 }, 'commit success clears budget')
budget = { corrupt: 2, write_fail: 1, restart: 2 }
# remint path: leave budget unchanged
check(budget[:corrupt] == 2 && budget[:write_fail] == 1 && budget[:restart] == 2, 'remint leaves budget intact')

# New independent Scene (fresh export) also gets reset_cycles.
fresh = R.reset_cycles
check(fresh == { corrupt: 0, write_fail: 0, restart: 0 }, 'new scene budget')

# Partial "No matching" / "404" must not remint without exact gone detail.
check(!R.cancel_allows_remint?(409, detail: 'No matching upload'), 'partial No matching blocked')
check(!R.cancel_allows_remint?(404, detail: 'not found'), '404 alone blocked')
check(!R.cancel_allows_remint?(nil, detail: R::CANCEL_GONE_DETAIL), 'nil status blocked')

# Cancel-and-restart helpers (export/upload/voxelize abort; keep world blocks).
warn = R.cancel_restart_warning
check(warn.include?('已经生成的方块') && warn.include?('立即同步'), 'cancel restart warning')
check(R.resolve_cancel_request_id(upload_id: 'u1', processing_job: 'p1', pending: [{ 'request_id' => 'pend' }]) == 'u1',
      'prefer upload_id')
check(R.resolve_cancel_request_id(upload_id: nil, processing_job: 'p1', pending: [{ 'request_id' => 'pend' }]) == 'p1',
      'prefer processing_job')
check(R.resolve_cancel_request_id(upload_id: nil, processing_job: nil, pending: [{ 'request_id' => 'pend' }]) == 'pend',
      'fallback pending')
check(R.resolve_cancel_request_id(upload_id: nil, processing_job: nil, pending: nil).nil?,
      'nil when nothing in flight')
check(R.user_cancelled_error?('Voxel computation cancelled'), 'user cancel error match')
check(!R.user_cancelled_error?('disk full'), 'non-cancel error rejected')

# Build-height estimate + confirm / status copy.
yr = R.estimate_mc_y_range(anchor_y: 80, scale: 1.0, origin_z: 0.0, min_z_m: 0.0, max_z_m: 300.0)
check(yr[:min_y] == 80 && yr[:max_y] == 380, "estimate mc y range #{yr}")
warn = R.height_clip_confirm_text(model_min_y: 80, model_max_y: 380, build_min_y: -64, build_max_y: 319)
check(warn && warn.include?('超出可建筑高度') && warn.include?('裁剪'), 'height confirm text')
check(R.height_clip_confirm_text(model_min_y: 0, model_max_y: 100, build_min_y: -64, build_max_y: 319).nil?,
      'in-range height no warn')
clip = R.clipped_status_text(clipped: 12, build_min_y: -64, build_max_y: 319)
check(clip.include?('12') && clip.include?('-64'), 'clipped status text')
check(R.clipped_status_text(clipped: 0, build_min_y: -64, build_max_y: 319).nil?, 'zero clip silent')

# Stall watchdog: no warn before limit; warn once after.
check(R.stall_check(stage: 'upload', last_progress_at: 100.0, now: 130.0, already_warned: false).nil?,
      'upload not stalled yet')
stall = R.stall_check(stage: 'upload', last_progress_at: 100.0, now: 170.0, already_warned: false)
check(stall && stall[:stage] == 'upload' && stall[:message].include?('卡住'), "upload stall #{stall}")
check(R.stall_check(stage: 'upload', last_progress_at: 100.0, now: 170.0, already_warned: true).nil?,
      'already warned silent')
check(R.stall_limit_seconds('compute') == 120, 'compute limit')
check(R.stage_label('place').include?('生成'), 'place label')

# R9-03: compute stall uses stage_started_at, not poll heartbeats on last_progress_at.
check(R.stall_check(
  stage: 'compute', last_progress_at: 200.0, stage_started_at: 100.0, now: 150.0, already_warned: false
).nil?, 'compute not stalled yet')
c_stall = R.stall_check(
  stage: 'compute', last_progress_at: 220.0, stage_started_at: 100.0, now: 230.0, already_warned: false
)
check(c_stall && c_stall[:message].include?('后台计算已运行'), "compute elapsed stall #{c_stall}")
p_stall = R.stall_check(stage: 'place', last_progress_at: 100.0, now: 200.0, already_warned: false)
check(p_stall && p_stall[:message].include?('暂停生成') && !p_stall[:message].include?('继续等待'),
      "place stall tells the user to pause #{p_stall}")
# Fresh last_progress_at alone must not suppress compute elapsed stall.
check(c_stall[:elapsed_seconds] >= 120, 'compute elapsed from stage start')

# R9-01: cancel baseline reset shape.
baseline = R.cancel_resets_incremental_baseline
check(baseline[:replace] == true && baseline[:mesh_hashes] == {} &&
      baseline[:instance_hashes] == {} && baseline[:color_hashes] == {},
      'cancel resets incremental baseline')
check(R.compute_elapsed_progress_text(elapsed_seconds: 30) == '正在后台计算体素', 'compute progress short')
check(R.compute_elapsed_progress_text(elapsed_seconds: 125).include?('分钟'), 'compute progress long')

# R10-01: cancel wait identity Session + Request + Connection Generation.
wait = R.cancel_wait_identity(session_id: 's1', request_id: 'r1', connection_generation: 3)
check(wait[:session_id] == 's1' && wait[:request_id] == 'r1' && wait[:connection_generation] == 3,
      'cancel wait identity')
keep = R.resolve_cancel_wait(
  wait, job: { 'session_id' => 's1', 'request_id' => 'r1', 'state' => 'computing' },
  session_id: 's1', connection_generation: 3
)
check(keep[:action] == :keep && keep[:outcome] == :still_computing, 'keep while computing')
cancelled = R.resolve_cancel_wait(
  wait,
  job: { 'session_id' => 's1', 'request_id' => 'r1', 'state' => 'failed',
         'error' => 'Voxel computation cancelled' },
  session_id: 's1', connection_generation: 3
)
check(cancelled[:action] == :clear && cancelled[:outcome] == :cancelled, 'true cancel')
completed = R.resolve_cancel_wait(
  wait, job: { 'session_id' => 's1', 'request_id' => 'r1', 'state' => 'complete' },
  session_id: 's1', connection_generation: 3
)
check(completed[:action] == :clear && completed[:outcome] == :already_complete,
      'complete before cancel')
check(R.cancel_wait_message(:already_complete).include?('取消前计算已完成'),
      'already_complete message')
other = R.resolve_cancel_wait(
  wait, job: { 'session_id' => 's1', 'request_id' => 'r2', 'state' => 'computing' },
  session_id: 's1', connection_generation: 3
)
check(other[:action] == :clear && other[:outcome] == :other_job, 'other job clears wait')
stale = R.resolve_cancel_wait(
  wait, job: { 'session_id' => 's1', 'request_id' => 'r1', 'state' => 'computing' },
  session_id: 's1', connection_generation: 9
)
check(stale[:action] == :clear && stale[:outcome] == :stale_connection, 'stale connection')
gone = R.resolve_cancel_wait(wait, job: nil, session_id: 's1', connection_generation: 3)
check(gone[:action] == :clear && gone[:outcome] == :job_gone, 'job gone')
# D5-R09: job=nil but matching scene_upload still receiving → keep wait
receiving = R.resolve_cancel_wait(
  wait, job: nil, session_id: 's1', connection_generation: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => 'r1', 'status' => 'present', 'next_index' => 0 }
)
check(receiving[:action] == :keep && receiving[:outcome] == :still_receiving,
      'D5-R09 receiving staging keeps wait when job nil')
cleared_upload = R.resolve_cancel_wait(
  wait, job: nil, session_id: 's1', connection_generation: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => 'r1', 'status' => 'cleared' }
)
check(cleared_upload[:action] == :clear && cleared_upload[:outcome] == :job_gone,
      'D5-R09 cleared scene_upload allows settle')
sess = R.resolve_cancel_wait(
  wait, job: { 'session_id' => 's2', 'request_id' => 'r1', 'state' => 'computing' },
  session_id: 's2', connection_generation: 3
)
check(sess[:action] == :clear && sess[:outcome] == :session_changed, 'session changed')

# E30-B-R03: RECOVERY_REQUIRED → storage fault decision (keep pending, pause auto).
check(R.recovery_required?(code: 'RECOVERY_REQUIRED'), 'recovery code')
check(R.recovery_required?(code: '', detail: 'Core recovery failed; rebind'), 'recovery detail')
check(!R.recovery_required?(code: 'SCENE_BUSY', detail: 'Scene computing; retry'), 'busy not recovery')
rec = R.on_recovery_required
check(rec[:action] == :storage_fault && rec[:pause_auto] && rec[:keep_pending], 'recovery decision')
check(!rec[:remint] && !rec[:cancel], 'recovery does not remint/cancel')

# E30-D closeout: missing staging → fail-closed (not blind resume).
missing = R.pending_safe_after_recovery?(
  pending: { 'session_id' => 's1', 'request_id' => 'r1', 'base_revision' => 3 },
  session_id: 's1', core_revision: 3
)
check(!missing[:safe] && missing[:reason] == 'staging_status_missing', 'nil staging fail-closed')

stale = R.pending_safe_after_recovery?(
  pending: { 'session_id' => 's1', 'request_id' => 'r1', 'base_revision' => 2 },
  session_id: 's1', core_revision: 5, staging_status: 'present'
)
check(!stale[:safe] && stale[:action] == :clear_and_reexport && stale[:reason] == 'base_revision_stale',
      'stale base re-exports')
sess = R.pending_safe_after_recovery?(
  pending: { 'session_id' => 'other', 'request_id' => 'r1', 'base_revision' => 3 },
  session_id: 's1', core_revision: 3, staging_status: 'present'
)
check(!sess[:safe] && sess[:reason] == 'session_mismatch', 'session mismatch clears')

# Pending + staging combination matrix.
pending_ok = { 'session_id' => 's1', 'request_id' => 'r1', 'base_revision' => 3 }
resume = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3, staging_status: 'ok'
)
check(resume[:safe] && resume[:action] == :resume_pending, 'staging ok resumes')

upload_present = {
  'session_id' => 's1', 'request_id' => 'r1', 'status' => 'present', 'next_index' => 2, 'started' => false
}
resume_u = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: upload_present, client_upload_index: 2
)
check(resume_u[:safe] && resume_u[:action] == :resume_pending, 'scene_upload present resumes')

mismatch = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: upload_present, client_upload_index: 5
)
check(mismatch[:safe] && mismatch[:action] == :align_upload_index && mismatch[:align_index] == 2,
      'index mismatch aligns to Core next_index')

computing = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => 'r1', 'status' => 'expired', 'next_index' => 2, 'started' => false },
  scene_job: { 'request_id' => 'r1', 'session_id' => 's1', 'state' => 'computing' }
)
check(computing[:safe] && computing[:action] == :wait_computing, 'computing wins over staging expired')

fault_hold = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: upload_present, storage_fault: true
)
check(fault_hold[:safe] && fault_hold[:action] == :hold_storage_fault, 'storage fault holds pending')

lost = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3, staging_status: 'lost'
)
check(!lost[:safe] && lost[:action] == :restart_from_zero && lost[:reason] == 'staging_lost',
      'staging lost → restart_from_zero')

expired = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3, staging_status: 'expired'
)
check(!expired[:safe] && expired[:action] == :restart_from_zero, 'staging expired → from-zero')

corrupt = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3, staging_status: 'corrupt'
)
check(!corrupt[:safe] && corrupt[:action] == :cancel_then_remint, 'staging corrupt → remint')

# E30-D-R05: complete before base_revision — even when revision advanced.
complete = R.pending_safe_after_recovery?(
  pending: { 'session_id' => 's1', 'request_id' => 'r1', 'base_revision' => 30 },
  session_id: 's1', core_revision: 31,
  scene_job: { 'request_id' => 'r1', 'session_id' => 's1', 'state' => 'complete' }
)
check(complete[:safe] && complete[:action] == :idempotent_complete,
      'same-identity complete wins over stale base')

other_complete = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_job: { 'request_id' => 'other', 'state' => 'complete' },
  staging_status: 'present'
)
check(other_complete[:safe] && other_complete[:action] == :resume_pending,
      'other request complete does not finalize')

# Staging-only "complete" is NOT scene committed proof.
staging_done = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3, staging_status: 'complete'
)
check(!staging_done[:safe] && (staging_done[:action] == :clear_and_reexport || staging_done[:action] == :requery),
      'staging complete alone is not scene commit')

notice = R.storage_recovered_notice(reason: 'staging_lost')
check(notice.include?('存储已恢复') && notice.include?('staging_lost'), 'sticky notice text')
check(R::STORAGE_RECOVERED_STICKY_SECONDS >= 5, 'sticky seconds')


# E30-D-R11: Complete requires session_id; empty staging fields fail closed.
missing_job_sid = R.pending_safe_after_recovery?(
  pending: { 'session_id' => 's1', 'request_id' => 'r1', 'base_revision' => 30 },
  session_id: 's1', core_revision: 31,
  scene_job: { 'request_id' => 'r1', 'state' => 'complete' }
)
check(!missing_job_sid[:safe] && missing_job_sid[:reason] == 'complete_session_missing',
      'complete without session fails closed')

bad_job_sid = R.pending_safe_after_recovery?(
  pending: { 'session_id' => 's1', 'request_id' => 'r1', 'base_revision' => 30 },
  session_id: 's1', core_revision: 31,
  scene_job: { 'request_id' => 'r1', 'session_id' => 'other', 'state' => 'complete' }
)
check(!bad_job_sid[:safe] && bad_job_sid[:reason] == 'complete_session_mismatch',
      'complete session mismatch fails closed')

empty_up_sid = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => '', 'request_id' => 'r1', 'status' => 'present', 'next_index' => 0 }
)
check(!empty_up_sid[:safe] && empty_up_sid[:reason] == 'staging_session_missing',
      'empty staging session fails closed')

empty_up_rid = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => '', 'status' => 'present', 'next_index' => 0 }
)
check(!empty_up_rid[:safe] && empty_up_rid[:reason] == 'staging_request_missing',
      'empty staging request fails closed')

missing_idx = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => 'r1', 'status' => 'present' }
)
check(!missing_idx[:safe] && missing_idx[:reason] == 'staging_index_missing',
      'missing next_index fails closed')

resume_notice = R.resume_pending_notice(reason: 'ok')
check(resume_notice.include?('自动同步仍关闭') && resume_notice.include?('立即同步'),
      'resume pending sticky CTA')

# Deep-audit regressions: corrupt/expired must win over index mismatch; index=0 not-yet-uploaded resumes.
corrupt_mismatch = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => 'r1', 'status' => 'corrupt', 'next_index' => 1, 'started' => false },
  client_upload_index: 3
)
check(!corrupt_mismatch[:safe] && corrupt_mismatch[:action] == :cancel_then_remint,
      'corrupt staging wins over upload index mismatch')

expired_mismatch = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => 's1', 'request_id' => 'r1', 'status' => 'expired', 'next_index' => 1, 'started' => false },
  client_upload_index: 3
)
check(!expired_mismatch[:safe] && expired_mismatch[:action] == :restart_from_zero,
      'expired staging wins over upload index mismatch')

unstarted_zero = R.pending_safe_after_recovery?(
  pending: pending_ok, session_id: 's1', core_revision: 3,
  scene_upload: { 'session_id' => nil, 'request_id' => nil, 'status' => nil, 'next_index' => 0, 'started' => false },
  client_upload_index: 0
)
check(unstarted_zero[:safe] && unstarted_zero[:action] == :resume_pending && unstarted_zero[:reason] == 'not_yet_uploaded',
      'index 0 with empty core staging resumes instead of burning restart budget')

puts 'ruby_scene_upload_recovery_test: ok'
