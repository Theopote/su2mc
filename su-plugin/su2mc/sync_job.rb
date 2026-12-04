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

    def resolve_job(current, job)
      if job.nil?
        begin_job(:automatic, generation: (current && current[:generation]) || 1)
      else
        job
      end
    end
  end
end
