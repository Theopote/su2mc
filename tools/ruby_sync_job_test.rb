#!/usr/bin/env ruby
# frozen_string_literal: true

require_relative '../su-plugin/su2mc/sync_job'

token_a = 101
token_b = 202

manual = SU2MC::SyncJob.begin_job(:manual_full, generation: 1, document_token: token_a)
raise 'manual job missing job_id' if (manual[:job_id] || '').empty?
raise 'manual job missing' unless SU2MC::SyncJob.prepare_clear_revoked?(
  manual, document_token: token_a, current_job_id: manual[:job_id]
)
raise 'self-attested job_id alone must fail' if SU2MC::SyncJob.prepare_clear_revoked?(
  manual, document_token: token_a, job_id: manual[:job_id], current_job_id: nil
)
raise 'cross-doc clear_revoked must fail' if SU2MC::SyncJob.prepare_clear_revoked?(
  manual, document_token: token_b, current_job_id: manual[:job_id]
)
raise 'wrong current job_id must fail' if SU2MC::SyncJob.prepare_clear_revoked?(
  manual, document_token: token_a, current_job_id: 'other'
)

auto = SU2MC::SyncJob.resolve_job(nil, nil, document_token: token_a, generation: 1)
raise 'automatic job should not clear revoked' if SU2MC::SyncJob.prepare_clear_revoked?(
  auto, document_token: token_a, current_job_id: auto[:job_id]
)
raise 'automatic intent wrong' unless auto[:intent] == :automatic

auto2 = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:manual_full, generation: 1, document_token: token_a),
  SU2MC::SyncJob.begin_job(:automatic, generation: 2, document_token: token_a),
  document_token: token_a,
  generation: 2
)
raise 'explicit automatic job leaked manual grant' if SU2MC::SyncJob.prepare_clear_revoked?(
  auto2, document_token: token_a, current_job_id: auto2[:job_id]
)

# Stale manual generation must demote to automatic (no clear_revoked revival).
stale = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:automatic, generation: 5, document_token: token_a),
  SU2MC::SyncJob.begin_job(:manual_full, generation: 2, document_token: token_a, job_id: 'j-stale'),
  document_token: token_a,
  generation: 5
)
raise 'stale manual must demote to automatic' unless stale[:intent] == :automatic
raise 'stale demoted clear_revoked' if SU2MC::SyncJob.prepare_clear_revoked?(
  stale, document_token: token_a, current_job_id: stale[:job_id]
)

cross = SU2MC::SyncJob.resolve_job(
  SU2MC::SyncJob.begin_job(:automatic, generation: 3, document_token: token_b),
  SU2MC::SyncJob.begin_job(:manual_full, generation: 1, document_token: token_a),
  document_token: token_b,
  generation: 3
)
raise 'cross-doc must demote to automatic' unless cross[:intent] == :automatic

puts 'ruby_sync_job_test: ok'
