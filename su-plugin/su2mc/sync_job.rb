# frozen_string_literal: true

module SU2MC
  # Sync job intent helpers shared by the SketchUp plugin and headless tests.
  module SyncJob
    module_function

    def begin_job(intent, generation:)
      { intent: intent, generation: generation }
    end

    def prepare_clear_revoked?(job)
      job && %i[manual_full manual_selection].include?(job[:intent])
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

    def resolve_job(current, job)
      if job.nil?
        begin_job(:automatic, generation: (current && current[:generation]) || 1)
      elsif current && !generation_current?(job, current[:generation] || current['generation'] || 1)
        begin_job(job[:intent] || job['intent'] || :automatic,
                  generation: current[:generation] || current['generation'] || 1)
      else
        job
      end
    end
  end
end
