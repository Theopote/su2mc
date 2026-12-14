# frozen_string_literal: true

require 'securerandom'

module SU2MC
  # Sync job intent helpers shared by the SketchUp plugin and headless tests.
  module SyncJob
    module_function

    def begin_job(intent, generation:, document_token: nil, job_id: nil)
      {
        intent: intent,
        generation: generation,
        document_token: document_token,
        job_id: job_id || SecureRandom.uuid
      }
    end

    def prepare_clear_revoked?(job, document_token: nil, job_id: nil)
      return false unless job.is_a?(Hash)
      return false unless %i[manual_full manual_selection].include?(job[:intent] || job['intent'])
      job_token = job[:document_token] || job['document_token']
      job_jid = job[:job_id] || job['job_id']
      return false if document_token.nil? || job_token.nil? || document_token != job_token
      return false if job_id && job_jid && job_id != job_jid
      true
    end

    # J-06: reject / refresh jobs whose generation is behind the plugin generation.
    def generation_current?(job, generation)
      return false unless job.is_a?(Hash)
      job_generation = job[:generation] || job['generation']
      return false if job_generation.nil?
      Integer(job_generation) == Integer(generation)
    rescue ArgumentError, TypeError
      false
    end

    def same_document_job?(job, document_token)
      return false unless job.is_a?(Hash)
      return false if document_token.nil?
      (job[:document_token] || job['document_token']) == document_token
    end

    # Stale generation may refresh generation only for same document_token.
    # Cross-doc or missing token → demote to automatic (no manual clear_revoked inheritance).
    def resolve_job(current, job, document_token: nil, generation: nil)
      gen = generation || (current && (current[:generation] || current['generation'])) || 1
      if job.nil?
        begin_job(:automatic, generation: gen, document_token: document_token)
      elsif !same_document_job?(job, document_token) && !document_token.nil?
        begin_job(:automatic, generation: gen, document_token: document_token)
      elsif current && !generation_current?(job, current[:generation] || current['generation'] || gen)
        if same_document_job?(job, document_token || (current && (current[:document_token] || current['document_token'])))
          begin_job(
            job[:intent] || job['intent'] || :automatic,
            generation: current[:generation] || current['generation'] || gen,
            document_token: document_token || job[:document_token] || job['document_token'],
            job_id: job[:job_id] || job['job_id']
          )
        else
          begin_job(:automatic, generation: gen, document_token: document_token)
        end
      else
        # Stamp document_token if missing on an otherwise valid job.
        if document_token && job.is_a?(Hash) && (job[:document_token] || job['document_token']).nil?
          job = job.merge(document_token: document_token)
          job[:job_id] ||= job['job_id'] || SecureRandom.uuid
        end
        job
      end
    end
  end
end
