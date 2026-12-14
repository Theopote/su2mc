# frozen_string_literal: true

# E30-D4.2: document admission, auto auth, pause/resume, reverse durable identity.
module SU2MC
  module DocumentLifecycle
    module_function

    # Runtime document identity: object_id (unsaved-safe, process-local only).
    def document_token(model)
      return nil if model.nil?
      model.object_id
    end

    def same_document?(bound_token, model)
      return false if bound_token.nil? || model.nil?
      bound_token == document_token(model)
    end

    # Save As keeps the same Ruby model object → same token; path alone must not rebind.
    def save_as_new_document?(bound_token, model, _new_path)
      !same_document?(bound_token, model)
    end

    # Effective auto = user wanted AND bound doc active AND not storage-fault paused away.
    def auto_effective?(auto_wanted:, document_active:, storage_fault:, paused_auto_for_document:)
      !!auto_wanted && !!document_active && !storage_fault && !paused_auto_for_document
    end

    # Leaving bound doc: keep auto_wanted + dirty; pause effective only when user wanted auto.
    def on_leave_bound_document(state)
      state = state.dup
      wanted = !!state[:auto_wanted]
      state[:auto_wanted] = wanted
      state[:paused_auto_for_document] = wanted
      state[:auto] = false
      # Dirty preserved for resume (D4-R08).
      state[:dirty] = !!state[:dirty]
      state
    end

    # Returning: restore effective only from auto_wanted (never from connection_wanted alone).
    def on_return_bound_document(state, connection_wanted:, storage_fault: false, document_active: true)
      state = state.dup
      wanted = !!state[:auto_wanted]
      state[:paused_auto_for_document] = false
      state[:auto] = auto_effective?(
        auto_wanted: wanted,
        document_active: document_active && !!connection_wanted,
        storage_fault: storage_fault,
        paused_auto_for_document: false
      )
      state
    end

    # Upload/export pause reasons — do not overload a single sync_abort bit.
    # :user_cancel sticky; :document_pause cleared on resume to bound+active.
    def upload_blocked?(user_cancel:, document_pause:, storage_fault:)
      !!user_cancel || !!document_pause || !!storage_fault
    end

    # Document switch reset table (process prefs excluded).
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
        # New document does not inherit prior auto authorization.
        auto_wanted: false,
        auto: false,
        dirty: false,
        paused_auto_for_document: false,
        document_paused: false
      }
    end

    # Pending ownership: keep committed/computing identity; isolate export-only pending.
    def pending_action_on_document_switch(pending_stage)
      case pending_stage
      when :exporting, :building_pending then :cancel_local
      when :uploading then :stop_segments_keep_identity
      when :commit_inflight, :computing, :minecraft_building then :keep_for_reconcile
      else :cancel_local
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

    # Lightweight status poll allowed while pending is kept for reconcile (not user-cancel).
    def health_poll_allowed?(pending:, user_cancel:, storage_fault:, exporting:, busy:, starting:)
      return false if busy || exporting || starting
      return true if pending.nil?
      return false if user_cancel
      # Pending kept: allow status (and storage-fault recovery status).
      true
    end

    def reverse_import_allowed?(bound_token, active_token)
      return false if bound_token.nil? || active_token.nil?
      bound_token == active_token
    end

    # Durable reverse receipt: session + job (not runtime object_id).
    def reverse_duplicate?(groups, job_id, session_id)
      return false if job_id.nil? || session_id.nil? || session_id.to_s.empty?
      groups.any? do |g|
        g[:reverse_job] == job_id &&
          (g[:reverse_session].nil? || g[:reverse_session].to_s.empty? ||
           g[:reverse_session].to_s == session_id.to_s)
      end
    end

    # Materials: never mutate existing same-named material.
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

    # Library stamp independent of plugin patch VERSION.
    def materials_library_stamp(palette_version, block_count)
      "palette=#{palette_version}|blocks=#{block_count}"
    end

    def observer_event_allowed?(bound_token, event_model_token)
      return false if bound_token.nil? || event_model_token.nil?
      bound_token == event_model_token
    end
  end
end
