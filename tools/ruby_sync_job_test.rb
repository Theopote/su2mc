#!/usr/bin/env ruby
# frozen_string_literal: true

# Exercises the production SyncJob module without SketchUp.

require_relative '../su-plugin/su2mc/sync_job'

token_a = 101
token_b = 202

manual = SU2MC::SyncJob.begin_job(:manual_full, generation: 1, document_token: token_a)
raise 'manual job missing job_id' if (manual[:job_id] || '').empty?
raise 'manual job missing' unless SU2MC::SyncJob.prepare_clear_revoked?(manual, document_token: token_a, job_id: manual[:job_id])
raise 'cross-doc clear_revoked must fail' if SU2MC::SyncJob.prepare_clear_revoked?(manual, document_token: token_b, job_id: manual[:job_id])
raise 'wrong job_id clear_revoked must fail' if SU2MC::SyncJob.prepare_clear_revoked?(manual, document_token: token_a, job_id: 'other')

auto = SU2MC::SyncJob.resolve_job(nil, nil, document_token: token_a, generation: 1)
raise 'automatic job should not clear revoked' if SU2MC::SyncJob.prepare_clear_revoked?(auto, document_token: token_a)
raise 'automatic intent wrong' unless auto[:intent] == :automatic
raise 'automatic missing document_token' unless auto[:document_token] == token_a

# Explicit job argument must not inherit a previous manual grant.
auto2 = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:manual_full, generation: 1, document_token: token_a),
  SU2MC::SyncJob.begin_job(:automatic, generation: 2, document_token: token_a),
  document_token: token_a,
  generation: 2
)
raise 'explicit automatic job leaked manual grant' if SU2MC::SyncJob.prepare_clear_revoked?(auto2, document_token: token_a)
raise 'explicit automatic intent wrong' unless auto2[:intent] == :automatic

# J-06: stale job generation is refreshed to the current generation (same document).
stale = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:automatic, generation: 5, document_token: token_a),
  SU2MC::SyncJob.begin_job(:manual_full, generation: 2, document_token: token_a, job_id: 'j-stale'),
  document_token: token_a,
  generation: 5
)
raise 'stale generation not refreshed' unless stale[:generation] == 5
raise 'stale intent should be preserved' unless stale[:intent] == :manual_full
raise 'generation_current? false negative' unless SU2MC::SyncJob.generation_current?(stale, 5)
raise 'generation_current? false positive' if SU2MC::SyncJob.generation_current?(stale, 4)

# Cross-document stale manual → demote to automatic (D4-R14).
cross = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:automatic, generation: 3, document_token: token_b),
  SU2MC::SyncJob.begin_job(:manual_full, generation: 1, document_token: token_a),
  document_token: token_b,
  generation: 3
)
raise 'cross-doc must demote to automatic' unless cross[:intent] == :automatic
raise 'cross-doc clear_revoked must not apply' if SU2MC::SyncJob.prepare_clear_revoked?(cross, document_token: token_b)

puts 'ruby_sync_job_test: ok'
