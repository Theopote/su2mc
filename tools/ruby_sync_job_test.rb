#!/usr/bin/env ruby
# frozen_string_literal: true

# Lightweight assertions for SyncJob intent isolation (no SketchUp runtime).

def begin_sync_job(store, intent, generation = 1)
  store[:sync_job] = { intent: intent, generation: generation }
end

def clear_sync_job(store)
  store[:sync_job] = nil
end

def prepare_clear_revoked(job)
  job && %i[manual_full manual_selection].include?(job[:intent])
end

def sync_now_job(store, job: nil)
  if job.nil?
    begin_sync_job(store, :automatic)
    job = store[:sync_job]
  else
    store[:sync_job] = job
  end
  job
end

store = {}
manual = begin_sync_job(store, :manual_full)
raise 'manual job missing' unless prepare_clear_revoked(manual)

# Connect/export failure must clear leftover manual grant before automatic sync.
clear_sync_job(store)
auto = sync_now_job(store, job: nil)
raise 'automatic job should not clear revoked' if prepare_clear_revoked(auto)
raise 'automatic intent wrong' unless auto[:intent] == :automatic

# Explicit job argument must not inherit a previous manual grant.
store[:sync_job] = { intent: :manual_full, generation: 1 }
auto2 = sync_now_job(store, job: begin_sync_job({}, :automatic))
raise 'explicit automatic job leaked manual grant' if prepare_clear_revoked(auto2)

puts 'ruby_sync_job_test: ok'
