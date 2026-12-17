# frozen_string_literal: true

require 'set'

# E30-D5.1: document admission, pending continuation, Core-confirmed handoff.
module SU2MC
  module DocumentLifecycle
    module_function

    AUTO_PAUSE_REASONS = %i[
      document_inactive
      storage_fault
      storage_resume_required
      recovery_budget_exhausted
      invalid_payload
      export_failed
      compute_failed
    ].freeze

    # Manual-resume gates that block authorized pending continuation (not auto_wanted).
    PENDING_MANUAL_RESUME_REASONS = %i[
      storage_resume_required
      recovery_budget_exhausted
      invalid_payload
      export_failed
      compute_failed
    ].freeze

    # D5-R10: lightweight pending admission after status reconcile.
    PENDING_MODES = %i[
      ready_to_resume
      wait_reconcile
      wait_computing
      manual_resume_required
    ].freeze

    # Runtime document identity: object_id (unsaved-safe, process-local only).
    def document_token(model)
      return nil if model.nil?
      model.object_id
    end

    def same_document?(bound_token, model)
      return false if bound_token.nil? || model.nil?
      bound_token == document_token(model)
    end

    def save_as_new_document?(bound_token, model, _new_path)
      !same_document?(bound_token, model)
    end

    def normalize_pause_reasons(reasons)
      set = reasons.is_a?(Set) ? reasons.dup : Set.new(Array(reasons))
      set.select! { |r| AUTO_PAUSE_REASONS.include?(r) }
      set
    end

    # Admission for automatic sync: wanted + active + no pause reasons + not storage_fault flag.
    def auto_admission_ok?(auto_wanted:, document_active:, storage_fault:, pause_reasons:)
      return false unless !!auto_wanted
      return false unless !!document_active
      return false if storage_fault
      reasons = normalize_pause_reasons(pause_reasons)
      reasons.empty?
    end

    # Back-compat wrapper used by older helpers/tests.
    def auto_effective?(auto_wanted:, document_active:, storage_fault:, paused_auto_for_document:,
                        pause_reasons: nil)
      reasons = pause_reasons
      reasons = Set.new([:document_inactive]) if reasons.nil? && paused_auto_for_document
      auto_admission_ok?(
        auto_wanted: auto_wanted,
        document_active: document_active,
        storage_fault: storage_fault,
        pause_reasons: reasons
      )
    end

    def on_leave_bound_document(state)
      state = state.dup
      wanted = !!state[:auto_wanted]
      state[:auto_wanted] = wanted
      state[:paused_auto_for_document] = wanted
      reasons = normalize_pause_reasons(state[:auto_pause_reasons])
      reasons.add(:document_inactive)
      state[:auto_pause_reasons] = reasons
      state[:auto] = false
      state[:dirty] = !!state[:dirty]
      state
    end

    def on_return_bound_document(state, connection_wanted:, storage_fault: false, document_active: true)
      state = state.dup
      wanted = !!state[:auto_wanted]
      state[:paused_auto_for_document] = false
      reasons = normalize_pause_reasons(state[:auto_pause_reasons])
      reasons.delete(:document_inactive)
      state[:auto_pause_reasons] = reasons
      state[:auto] = auto_admission_ok?(
        auto_wanted: wanted,
        document_active: document_active && !!connection_wanted,
        storage_fault: storage_fault,
        pause_reasons: reasons
      )
      state
    end

    def upload_blocked?(user_cancel:, document_pause:, storage_fault:)
      !!user_cancel || !!document_pause || !!storage_fault
    end

    def pending_manual_resume_blocking?(pause_reasons)
      reasons = normalize_pause_reasons(pause_reasons)
      PENDING_MANUAL_RESUME_REASONS.any? { |r| reasons.include?(r) }
    end

    # Authorized pending continuation: identity + recovery gates; ignores auto_wanted.
    def pending_continuation_ok?(bound_token:, pending_token:, active_token:,
                                 user_cancel:, document_pause:, storage_fault:,
                                 pause_reasons:, pending_mode: nil)
      return false unless upload_continuation_allowed?(
        bound_token, pending_token, active_token,
        user_cancel: user_cancel, document_pause: document_pause, storage_fault: storage_fault
      )
      return false if pending_manual_resume_blocking?(pause_reasons)
      return false unless pending_mode_allows_send?(pending_mode)
      true
    end

    # Map recovery decision (+ pause reasons) onto @pending_mode.
    def pending_mode_from_decision(action, pause_reasons: nil)
      return :manual_resume_required if pending_manual_resume_blocking?(pause_reasons)
      case action
      when :resume_pending, :align_upload_index
        :ready_to_resume
      when :requery, :hold_storage_fault
        :wait_reconcile
      when :wait_computing
        :wait_computing
      when :idempotent_complete, :restart_from_zero, :cancel_then_remint,
           :clear_and_reexport, :clear_pending
        nil
      else
        nil
      end
    end

    # D15-01: nil = unknown/unreconciled — fail closed. Fresh payloads must set :ready_to_resume.
    def pending_mode_allows_send?(mode)
      mode == :ready_to_resume
    end

    # Status-poll under manual_resume: do not remint / restart / burn cycles.
    def pending_mode_status_readonly?(mode)
      mode == :manual_resume_required
    end

    def pending_mode_blocks_send?(mode)
      mode == :wait_reconcile || mode == :wait_computing || mode == :manual_resume_required
    end

    DOCUMENT_LOCAL_KEYS = %i[
      mesh_cache mesh_hashes instance_hashes color_hashes roots sync_job
      export_model export_timer upload_id upload_text upload_index
      tracking_import progress sync_stage sync_stage_started_at sync_last_progress_at
      sync_progress_token sync_stall_warned replace mesh_cache_epoch
    ].freeze

    def document_local_reset
      {
        mesh_cache: {},
        mesh_hashes: {},
        instance_hashes: {},
        color_hashes: {},
        roots: [],
        sync_job: nil,
        export_model: nil,
        export_timer: nil,
        upload_id: nil,
        upload_text: nil,
        upload_index: 0,
        tracking_import: false,
        progress: nil,
        sync_stage: nil,
        sync_stage_started_at: nil,
        sync_last_progress_at: nil,
        sync_progress_token: nil,
        sync_stall_warned: false,
        replace: true,
        mesh_cache_epoch: 0,
        auto_wanted: false,
        auto: false,
        dirty: false,
        paused_auto_for_document: false,
        document_paused: false
      }
    end

    # Leave-bound: may keep uploading identity for same-doc resume.
    # Cross-doc handoff (R26): Core-cancel+wait for in-flight upload/compute;
    # local cancel only for pre-upload stages.
    def pending_action_on_document_switch(pending_stage, handoff: false)
      if handoff
        case pending_stage
        when :exporting, :building_pending, :idle then :cancel_local
        when :uploading, :commit_inflight, :computing, :minecraft_building
          :core_cancel_then_wait
        else
          :cancel_local
        end
      else
        case pending_stage
        when :exporting, :building_pending then :cancel_local
        when :uploading then :stop_segments_keep_identity
        when :commit_inflight, :computing, :minecraft_building then :keep_for_reconcile
        else :cancel_local
        end
      end
    end

    def upload_continuation_allowed?(bound_token, pending_token, active_token,
                                     user_cancel:, document_pause:, storage_fault:)
      return false if upload_blocked?(
        user_cancel: user_cancel, document_pause: document_pause, storage_fault: storage_fault
      )
      return false if bound_token.nil? || pending_token.nil?
      return false unless bound_token == pending_token
      return false unless active_token.nil? || active_token == bound_token
      true
    end

    def health_poll_allowed?(pending:, user_cancel:, storage_fault:, exporting:, busy:, starting:)
      return false if busy || exporting || starting
      return true if pending.nil?
      return false if user_cancel
      true
    end

    def reverse_import_allowed?(bound_token, active_token)
      return false if bound_token.nil? || active_token.nil?
      bound_token == active_token
    end

    def reverse_duplicate?(groups, job_id, session_id)
      return false if job_id.nil? || session_id.nil? || session_id.to_s.empty?
      groups.any? do |g|
        g[:reverse_job] == job_id &&
          (g[:reverse_session].nil? || g[:reverse_session].to_s.empty? ||
           g[:reverse_session].to_s == session_id.to_s)
      end
    end

    def material_install_plan(existing_names, block_ids)
      create = []
      skip = []
      block_ids.each do |block|
        if existing_names.include?(block)
          skip << block
        else
          create << block
        end
      end
      { create: create, skip: skip }
    end

    def materials_library_stamp(palette_version, block_count)
      "palette=#{palette_version}|blocks=#{block_count}"
    end

    def observer_event_allowed?(bound_token, event_model_token)
      return false if bound_token.nil? || event_model_token.nil?
      bound_token == event_model_token
    end

    # Adaptive quiet window after export abort streaks (seconds).
    def sync_quiet_seconds(abort_streak:, base: 0.35, max: 2.5)
      streak = [Integer(abort_streak || 0), 0].max
      quiet = base * (1.0 + [streak, 6].min * 0.35)
      [[quiet, base].max, max].min
    end
  end
end
