#!/usr/bin/env ruby
# frozen_string_literal: true

# Exercises the production SyncJob module without SketchUp.

require_relative '../su-plugin/su2mc/sync_job'

manual = SU2MC::SyncJob.begin_job(:manual_full, generation: 1)
raise 'manual job missing' unless SU2MC::SyncJob.prepare_clear_revoked?(manual)

auto = SU2MC::SyncJob.resolve_job(nil, nil)
raise 'automatic job should not clear revoked' if SU2MC::SyncJob.prepare_clear_revoked?(auto)
raise 'automatic intent wrong' unless auto[:intent] == :automatic

# Explicit job argument must not inherit a previous manual grant.
auto2 = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:manual_full, generation: 1),
  SU2MC::SyncJob.begin_job(:automatic, generation: 2)
)
raise 'explicit automatic job leaked manual grant' if SU2MC::SyncJob.prepare_clear_revoked?(auto2)
raise 'explicit automatic intent wrong' unless auto2[:intent] == :automatic

# J-06: stale job generation is refreshed to the current generation.
stale = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:automatic, generation: 5),
  SU2MC::SyncJob.begin_job(:manual_full, generation: 2)
)
raise 'stale generation not refreshed' unless stale[:generation] == 5
raise 'stale intent should be preserved' unless stale[:intent] == :manual_full
raise 'generation_current? false negative' unless SU2MC::SyncJob.generation_current?(stale, 5)
raise 'generation_current? false positive' if SU2MC::SyncJob.generation_current?(stale, 4)

puts 'ruby_sync_job_test: ok'
