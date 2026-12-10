# frozen_string_literal: true

# E27-R06: scene upload recovery decisions + remint sequence (no SketchUp).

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
check(R.cancel_allows_remint?(409, detail: 'No matching scene computation is running'),
      'cancel gone allows remint')
check(!R.cancel_allows_remint?(500, detail: 'boom'), 'cancel 500 blocks remint')
check(R.budget_open?(2) && !R.budget_open?(3), 'budget_open')
check(R.reset_cycles == { corrupt: 0, write_fail: 0 }, 'reset_cycles')

# R7-03: restart-from-zero codes keep pending; remint except out-of-order.
check(R.restart_from_zero?(code: 'SCENE_UPLOAD_EXPIRED'), 'expired code')
check(R.restart_from_zero?(code: '', detail: 'Upload restarted; resend from segment zero'),
      'restarted detail')
exp = R.on_restart_from_zero(code: 'SCENE_UPLOAD_EXPIRED')
check(exp[:remint] && exp[:keep_pending] && exp[:action] == :remint_from_zero, 'expired remint')
ooo = R.on_restart_from_zero(code: 'SCENE_SEGMENT_OUT_OF_ORDER')
check(!ooo[:remint] && ooo[:action] == :reset_index, 'out-of-order keeps identity')

puts 'ruby_scene_upload_recovery_test: ok'
