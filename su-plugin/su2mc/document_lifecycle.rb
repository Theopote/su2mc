# frozen_string_literal: true

# E30-D4.1: single-document admission / identity helpers (no SketchUp dependency).
module SU2MC
  module DocumentLifecycle
    module_function

    # Runtime document identity: object_id (unsaved-safe). Path is metadata only.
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

    # Switching away: pause auto sync; do not inherit authorization onto the new active model.
    def on_leave_bound_document(state)
      state = state.dup
      state[:auto] = false
      state[:dirty] = false
      state[:paused_auto_for_document] = true
      state
    end

    # Returning to bound doc: restore auto only when user still wants connection and previously paused for leave.
    def on_return_bound_document(state, connection_wanted:)
      state = state.dup
      if connection_wanted && state[:paused_auto_for_document]
        state[:auto] = true
      end
      state[:paused_auto_for_document] = false
      state
    end

    # Document switch reset table (process prefs excluded).
    DOCUMENT_LOCAL_KEYS = %i[
      mesh_cache mesh_hashes instance_hashes color_hashes roots sync_job
      export_model export_timer upload_id upload_text upload_index
      tracking_import progress sync_stage sync_stage_started_at sync_last_progress_at
      sync_progress_token sync_stall_warned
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
        auto: false,
        dirty: false,
        paused_auto_for_document: false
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

    def upload_continuation_allowed?(bound_token, pending_token, active_token, sync_abort:, storage_fault:)
      return false if sync_abort || storage_fault
      return false if bound_token.nil? || pending_token.nil?
      return false unless bound_token == pending_token
      return false unless active_token.nil? || active_token == bound_token
      true
    end

    def reverse_import_allowed?(bound_token, active_token)
      return false if bound_token.nil? || active_token.nil?
      bound_token == active_token
    end

    def reverse_duplicate?(groups, job_id, document_token)
      groups.any? do |g|
        g[:reverse_job] == job_id && (g[:document_token].nil? || g[:document_token] == document_token)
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
