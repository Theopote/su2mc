# frozen_string_literal: true

require 'set'
require_relative '../su-plugin/su2mc/document_lifecycle'

def check(value, detail)
  raise detail unless value
end

D = SU2MC::DocumentLifecycle

model_a = Object.new
model_b = Object.new
token_a = D.document_token(model_a)
token_b = D.document_token(model_b)
check(token_a != token_b, 'distinct models need distinct tokens')

# Auto OFF leave/return
left_off = D.on_leave_bound_document(
  auto_wanted: false, dirty: true, paused_auto_for_document: false, auto_pause_reasons: Set.new
)
check(left_off[:auto_wanted] == false, 'leave keeps auto_wanted false')
check(left_off[:dirty] == true, 'leave preserves dirty')
check(left_off[:auto_pause_reasons].include?(:document_inactive), 'leave adds document_inactive')
returned_off = D.on_return_bound_document(left_off, connection_wanted: true)
check(returned_off[:auto] == false, 'A→B→A with auto OFF stays OFF')
check(!returned_off[:auto_pause_reasons].include?(:document_inactive), 'return clears document_inactive')

# Auto ON + recovery pause must block admission
check(!D.auto_admission_ok?(
  auto_wanted: true, document_active: true, storage_fault: false,
  pause_reasons: Set[:recovery_budget_exhausted]
), 'budget exhausted blocks auto')
check(D.auto_admission_ok?(
  auto_wanted: true, document_active: true, storage_fault: false, pause_reasons: Set.new
), 'empty reasons allow auto')

left_on = D.on_leave_bound_document(
  auto_wanted: true, dirty: true, paused_auto_for_document: false,
  auto_pause_reasons: Set[:recovery_budget_exhausted]
)
check(left_on[:auto_pause_reasons].include?(:recovery_budget_exhausted), 'leave keeps recovery pause')
returned_on = D.on_return_bound_document(left_on, connection_wanted: true)
check(returned_on[:auto] == false, 'return must not clear recovery pause')
check(returned_on[:auto_wanted] == true, 'wanted preserved')

# Handoff uses Core cancel+wait for in-flight upload/compute
check(D.pending_action_on_document_switch(:uploading, handoff: true) == :core_cancel_then_wait, 'handoff core cancel upload')
check(D.pending_action_on_document_switch(:computing, handoff: true) == :core_cancel_then_wait, 'handoff core cancel compute')
check(D.pending_action_on_document_switch(:building_pending, handoff: true) == :cancel_local, 'handoff local pre-upload')
check(D.pending_action_on_document_switch(:uploading, handoff: false) == :stop_segments_keep_identity, 'same-doc keep')

# Pending continuation ignores auto_wanted but honors manual resume gates
check(D.pending_continuation_ok?(
  bound_token: token_a, pending_token: token_a, active_token: token_a,
  user_cancel: false, document_pause: false, storage_fault: false,
  pause_reasons: Set.new, pending_mode: :ready_to_resume
), 'pending ok without auto')
check(!D.pending_continuation_ok?(
  bound_token: token_a, pending_token: token_a, active_token: token_a,
  user_cancel: false, document_pause: false, storage_fault: false,
  pause_reasons: Set[:storage_resume_required], pending_mode: :ready_to_resume
), 'storage resume blocks pending')
check(!D.pending_continuation_ok?(
  bound_token: token_a, pending_token: token_a, active_token: token_a,
  user_cancel: false, document_pause: false, storage_fault: false,
  pause_reasons: Set[:recovery_budget_exhausted], pending_mode: :ready_to_resume
), 'budget blocks pending')

# D5-R10: pending_mode gates
check(D.pending_mode_from_decision(:requery) == :wait_reconcile, 'requery → wait_reconcile')
check(D.pending_mode_from_decision(:resume_pending) == :ready_to_resume, 'resume → ready')
check(D.pending_mode_from_decision(:align_upload_index) == :ready_to_resume, 'align → ready')
check(D.pending_mode_from_decision(:wait_computing) == :wait_computing, 'wait_computing mode')
check(D.pending_mode_from_decision(:requery, pause_reasons: Set[:recovery_budget_exhausted]) == :manual_resume_required,
      'budget overrides to manual_resume')
check(D.pending_mode_allows_send?(:ready_to_resume), 'ready allows send')
check(!D.pending_mode_allows_send?(nil), 'D15-01 nil fails closed')
check(!D.pending_mode_allows_send?(:wait_reconcile), 'requery blocks send')
check(!D.pending_mode_allows_send?(:wait_computing), 'computing blocks send')
check(D.pending_mode_status_readonly?(:manual_resume_required), 'manual is status-readonly')
check(!D.pending_continuation_ok?(
  bound_token: token_a, pending_token: token_a, active_token: token_a,
  user_cancel: false, document_pause: false, storage_fault: false,
  pause_reasons: Set.new, pending_mode: :wait_reconcile
), 'wait_reconcile blocks continuation')
check(!D.pending_continuation_ok?(
  bound_token: token_a, pending_token: token_a, active_token: token_a,
  user_cancel: false, document_pause: false, storage_fault: false,
  pause_reasons: Set.new, pending_mode: nil
), 'D15-01 nil mode blocks continuation')
check(D.pending_continuation_ok?(
  bound_token: token_a, pending_token: token_a, active_token: token_a,
  user_cancel: false, document_pause: false, storage_fault: false,
  pause_reasons: Set.new, pending_mode: :ready_to_resume
), 'ready_to_resume allows continuation')

# Quiet window grows with abort streak
q0 = D.sync_quiet_seconds(abort_streak: 0)
q3 = D.sync_quiet_seconds(abort_streak: 3)
check(q0 == 0.35, "base quiet=#{q0}")
check(q3 > q0 && q3 <= 2.5, "adaptive quiet=#{q3}")

# Reverse durable
groups = [{ reverse_job: 'j1', reverse_session: 'sess-a' }]
check(D.reverse_duplicate?(groups, 'j1', 'sess-a'), 'session+job dedup')
check(!D.observer_event_allowed?(token_a, nil), 'unknown observer fail-closed')

puts 'ruby_document_lifecycle_test: ok'
