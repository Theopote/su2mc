# frozen_string_literal: true

# E30-D4.2: SketchUp document admission / isolation (no live SketchUp).

require_relative '../su-plugin/su2mc/document_lifecycle'

def check(value, detail)
  raise detail unless value
end

D = SU2MC::DocumentLifecycle

# --- Document identity ---
model_a = Object.new
model_b = Object.new
token_a = D.document_token(model_a)
token_b = D.document_token(model_b)
check(token_a != token_b, 'distinct models need distinct tokens')
check(D.same_document?(token_a, model_a), 'same_document A')
check(!D.same_document?(token_a, model_b), 'A must not match B')
check(!D.save_as_new_document?(token_a, model_a, '/tmp/a.skp'), 'Save As same object is not a new document')
check(D.save_as_new_document?(token_a, model_b, '/tmp/a.skp'), 'different object is a new document even with same path')

# --- Leave / return authorization (D4-R07) ---
# Auto was OFF: leave must not invent pause that turns ON on return.
left_off = D.on_leave_bound_document(auto_wanted: false, dirty: true, paused_auto_for_document: false)
check(left_off[:auto_wanted] == false, 'leave keeps auto_wanted false')
check(left_off[:paused_auto_for_document] == false, 'leave must not pause when auto was OFF')
check(left_off[:dirty] == true, 'leave must preserve dirty')
check(left_off[:auto] == false, 'leave clears effective')
returned_off = D.on_return_bound_document(left_off, connection_wanted: true)
check(returned_off[:auto] == false, 'A→B→A with auto OFF must stay OFF')
check(returned_off[:auto_wanted] == false, 'return must not invent auto_wanted')

# Auto was ON: leave pauses; return restores effective from auto_wanted.
left_on = D.on_leave_bound_document(auto_wanted: true, dirty: true, paused_auto_for_document: false)
check(left_on[:auto_wanted] == true && left_on[:paused_auto_for_document] == true, 'leave pauses when wanted')
check(left_on[:dirty] == true, 'leave preserves dirty when auto ON')
returned_on = D.on_return_bound_document(left_on, connection_wanted: true, storage_fault: false)
check(returned_on[:auto] == true && returned_on[:auto_wanted] == true, 'return restores effective from auto_wanted')
denied = D.on_return_bound_document(left_on, connection_wanted: false)
check(denied[:auto] == false && denied[:auto_wanted] == true, 'no connection → effective off, wanted kept')
faulted = D.on_return_bound_document(left_on, connection_wanted: true, storage_fault: true)
check(faulted[:auto] == false && faulted[:auto_wanted] == true, 'storage fault blocks effective')

# Repeat leave/return must not flip auto_wanted.
again = D.on_leave_bound_document(returned_on.merge(dirty: false))
check(again[:auto_wanted] == true, 'repeat leave keeps auto_wanted')
again_ret = D.on_return_bound_document(again, connection_wanted: true)
check(again_ret[:auto_wanted] == true && again_ret[:auto] == true, 'repeat return still ON')

# --- Pending stage actions ---
check(D.pending_action_on_document_switch(:exporting) == :cancel_local, 'export cancel')
check(D.pending_action_on_document_switch(:uploading) == :stop_segments_keep_identity, 'upload keep')
check(D.pending_action_on_document_switch(:commit_inflight) == :keep_for_reconcile, 'commit keep')
check(D.pending_action_on_document_switch(:computing) == :keep_for_reconcile, 'compute keep')

# --- Upload continuation (D4-R08) ---
check(D.upload_continuation_allowed?(token_a, token_a, token_a,
                                     user_cancel: false, document_pause: false, storage_fault: false),
      'same-doc upload allowed')
check(!D.upload_continuation_allowed?(token_a, token_a, token_b,
                                      user_cancel: false, document_pause: false, storage_fault: false),
      'active B blocks A upload')
check(!D.upload_continuation_allowed?(token_a, token_a, token_a,
                                      user_cancel: false, document_pause: true, storage_fault: false),
      'document_pause blocks upload')
check(!D.upload_continuation_allowed?(token_a, token_a, token_a,
                                      user_cancel: true, document_pause: false, storage_fault: false),
      'user_cancel blocks upload')
check(D.health_poll_allowed?(pending: Object.new, user_cancel: false, storage_fault: false,
                             exporting: false, busy: false, starting: false),
      'reconcile pending allows health poll')
check(!D.health_poll_allowed?(pending: Object.new, user_cancel: true, storage_fault: false,
                              exporting: false, busy: false, starting: false),
      'user_cancel blocks health poll')

# --- Reverse durable identity (D4-R11) ---
check(D.reverse_import_allowed?(token_a, token_a), 'reverse on bound+active')
check(!D.reverse_import_allowed?(token_a, token_b), 'reverse must not enter B')
groups = [
  { reverse_job: 'j1', reverse_session: 'sess-a' },
  { reverse_job: 'j2', reverse_session: 'sess-b' }
]
check(D.reverse_duplicate?(groups, 'j1', 'sess-a'), 'A receipt finds A group by session+job')
check(!D.reverse_duplicate?(groups, 'j1', 'sess-b'), 'wrong session must not match')
# Reopen: runtime token changed; durable session+job still dedups.
check(D.reverse_duplicate?(groups, 'j1', 'sess-a'), 'ACK-loss / reopen retry is idempotent')

# --- Observer ownership ---
check(D.observer_event_allowed?(token_a, token_a), 'bound observer ok')
check(!D.observer_event_allowed?(token_a, token_b), 'stale observer ignored')
check(!D.observer_event_allowed?(nil, token_a), 'unbound ignores events')
check(!D.observer_event_allowed?(token_a, nil), 'unknown source fail-closed')

# --- Document local reset keys ---
reset = D.document_local_reset
%i[mesh_cache mesh_hashes instance_hashes color_hashes roots sync_job upload_id
   auto_wanted auto dirty replace mesh_cache_epoch].each do |key|
  check(reset.key?(key), "reset missing #{key}")
end
check(reset[:auto_wanted] == false, 'reset clears auto_wanted for new doc')
check(reset[:replace] == true, 'reset sets replace baseline')
check(reset[:mesh_cache] == {}, 'reset clears mesh cache')

# --- Materials non-destructive ---
plan = D.material_install_plan(%w[minecraft:white_concrete minecraft:stone],
                               %w[minecraft:white_concrete minecraft:orange_concrete minecraft:stone])
check(plan[:skip] == %w[minecraft:white_concrete minecraft:stone], "skip existing plan=#{plan.inspect}")
check(plan[:create] == %w[minecraft:orange_concrete], "create only missing plan=#{plan.inspect}")
stamp = D.materials_library_stamp('7', 120)
check(!stamp.include?('0.10.'), "stamp must not embed plugin VERSION stamp=#{stamp}")

puts 'ruby_document_lifecycle_test: ok'
