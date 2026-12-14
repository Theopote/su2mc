# frozen_string_literal: true

# E30-D4.1: SketchUp document admission / isolation (no live SketchUp).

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

# --- Leave / return authorization ---
left = D.on_leave_bound_document(auto: true, dirty: true, paused_auto_for_document: false)
check(left[:auto] == false && left[:dirty] == false && left[:paused_auto_for_document],
      "leave must pause auto left=#{left.inspect}")
returned = D.on_return_bound_document(left, connection_wanted: true)
check(returned[:auto] == true && !returned[:paused_auto_for_document],
      "return with connection_wanted restores auto returned=#{returned.inspect}")
denied = D.on_return_bound_document(left, connection_wanted: false)
check(denied[:auto] == false, 'return without connection_wanted must not restore auto')

# --- Pending stage actions ---
check(D.pending_action_on_document_switch(:exporting) == :cancel_local, 'export cancel')
check(D.pending_action_on_document_switch(:uploading) == :stop_segments_keep_identity, 'upload keep')
check(D.pending_action_on_document_switch(:commit_inflight) == :keep_for_reconcile, 'commit keep')
check(D.pending_action_on_document_switch(:computing) == :keep_for_reconcile, 'compute keep')

# --- Upload continuation ---
check(D.upload_continuation_allowed?(token_a, token_a, token_a, sync_abort: false, storage_fault: false),
      'same-doc upload allowed')
check(!D.upload_continuation_allowed?(token_a, token_a, token_b, sync_abort: false, storage_fault: false),
      'active B blocks A upload')
check(!D.upload_continuation_allowed?(token_a, token_b, token_a, sync_abort: false, storage_fault: false),
      'pending from B blocked on A')
check(!D.upload_continuation_allowed?(token_a, token_a, token_a, sync_abort: true, storage_fault: false),
      'abort blocks upload')

# --- Reverse ---
check(D.reverse_import_allowed?(token_a, token_a), 'reverse on bound+active')
check(!D.reverse_import_allowed?(token_a, token_b), 'reverse must not enter B')
groups = [
  { reverse_job: 'j1', document_token: token_a },
  { reverse_job: 'j2', document_token: token_b }
]
check(D.reverse_duplicate?(groups, 'j1', token_a), 'A receipt finds A group')
check(!D.reverse_duplicate?(groups, 'j1', token_b), 'B must not treat A group as its duplicate for wrong doc write')
check(D.reverse_duplicate?(groups, 'j1', token_a), 'ACK-loss retry on A is idempotent')

# --- Observer ownership ---
check(D.observer_event_allowed?(token_a, token_a), 'bound observer ok')
check(!D.observer_event_allowed?(token_a, token_b), 'stale observer ignored')
check(!D.observer_event_allowed?(nil, token_a), 'unbound ignores events')

# --- Document local reset keys ---
reset = D.document_local_reset
%i[mesh_cache mesh_hashes instance_hashes color_hashes roots sync_job upload_id auto dirty].each do |key|
  check(reset.key?(key), "reset missing #{key}")
end
check(reset[:auto] == false, 'reset pauses auto')
check(reset[:mesh_cache] == {}, 'reset clears mesh cache')

# --- Materials non-destructive ---
plan = D.material_install_plan(%w[minecraft:white_concrete minecraft:stone],
                               %w[minecraft:white_concrete minecraft:orange_concrete minecraft:stone])
check(plan[:skip] == %w[minecraft:white_concrete minecraft:stone], "skip existing plan=#{plan.inspect}")
check(plan[:create] == %w[minecraft:orange_concrete], "create only missing plan=#{plan.inspect}")
stamp = D.materials_library_stamp('7', 120)
check(!stamp.include?('0.10.'), "stamp must not embed plugin VERSION stamp=#{stamp}")
check(stamp == 'palette=7|blocks=120', "stamp format stamp=#{stamp}")
stamp2 = D.materials_library_stamp('7', 120)
check(stamp == stamp2, 'palette stamp stable across plugin patch versions')

puts 'ruby_document_lifecycle_test: ok'
