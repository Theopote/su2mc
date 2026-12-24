# frozen_string_literal: true
require 'sketchup.rb'
require 'json'
require 'digest'
require 'securerandom'
require 'fileutils'
require 'set'
require_relative 'service'
require_relative 'reverse'
require_relative 'incremental'
require_relative 'sync_job'
require_relative 'scene_upload_recovery'
require_relative 'document_lifecycle'

module SU2MC
  METERS = 0.0254
  IDENTITY = Geom::Transformation.new
  VERSION = '0.10.80'
  EXTENSION_NAME = 'SU2MC'

  class Changes < Sketchup::ModelObserver
    def onTransactionCommit(model); SU2MC.observe_model_event(model) { SU2MC.changed }; end
    def onTransactionUndo(model); SU2MC.observe_model_event(model) { SU2MC.changed(invalidate: true) }; end
    def onTransactionRedo(model); SU2MC.observe_model_event(model) { SU2MC.changed(invalidate: true) }; end
    def onActivePathChanged(model); SU2MC.observe_model_event(model) { SU2MC.changed(invalidate: true) }; end
    def onEraseAll(model); SU2MC.observe_model_event(model) { SU2MC.changed(invalidate: true) }; end
  end

  CONCRETE_PALETTE_CATEGORIES = %w[concrete wool terracotta glazed_terracotta stone wood earth glass metal plants lighting functional].freeze
  PALETTES = (%w[all full_cube stable] + CONCRETE_PALETTE_CATEGORIES).to_h { |id| [id, [id]] }.freeze
  # Bump when material_rgb sampling changes so cached meshes rebuild with RGBA / new color data.
  COLOR_SOURCE_VERSION = 4
  SWATCHES_PATH = File.join(__dir__, 'materials', 'stable_swatches.json').freeze

  class MaterialChanges < Sketchup::MaterialsObserver
    def onMaterialChange(materials, _material); SU2MC.observe_materials_event(materials) { SU2MC.material_changed }; end
    def onMaterialUndoRedo(materials, _material); SU2MC.observe_materials_event(materials) { SU2MC.changed(invalidate: true) }; end
    def onMaterialRemove(materials, _material); SU2MC.observe_materials_event(materials) { SU2MC.changed(invalidate: true) }; end
  end

  class LayerChanges < Sketchup::LayersObserver
    def onLayerChanged(layers, _layer); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
    def onLayerFolderChanged(layers, _folder); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
    def onLayerFolderRemoved(layers, _folder); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
    def onLayerFolderAdded(layers, _folder); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
    def onParentFolderChanged(layers, _layer); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
    def onRemoveAllLayers(layers); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
    def onLayerRemoved(layers, _layer); SU2MC.observe_layers_event(layers) { SU2MC.changed(invalidate: true) }; end
  end

  class GeometryChanges < Sketchup::EntitiesObserver
    def onElementAdded(entities, entity); SU2MC.geometry_changed(entities, entity); end
    def onElementModified(entities, entity); SU2MC.geometry_changed(entities, entity); end
    def onElementRemoved(entities, _id); SU2MC.geometry_changed(entities); end
    def onEraseEntities(entities); SU2MC.geometry_changed(entities); end
  end

  # D4-R01: lightweight app-level document lifecycle (single bound sync source).
  class AppLifecycle < Sketchup::AppObserver
    def onNewModel(model); SU2MC.handle_app_document_event(:new, model); end
    def onOpenModel(model); SU2MC.handle_app_document_event(:open, model); end
    def onActivateModel(model); SU2MC.handle_app_document_event(:activate, model); end

    def onUnloadExtension(extension_name)
      return unless extension_name.to_s == EXTENSION_NAME
      SU2MC.shutdown!
    end

    def onQuit
      SU2MC.shutdown!
    end
  end

  class << self
    def boot
      @shutdown = false
      @timer_ids = []
      @status = '点击启动并连接，再用游戏中的同步工具右键设置参考点。'
      @auto_wanted = false
      @auto = false
      @auto_pause_reasons = Set.new
      @document_paused = false
      @sync_abort = false # user_cancel only after D4-R08
      @observer_attach = { model: false, materials: false, layers: false, entities: false }
      @mesh_cache_epoch = 0
      @force_full_mesh = ENV['SU2MC_FORCE_FULL_MESH'] == '1'
      @sync_quiet_s = 0.35
      @export_abort_streak = 0
      @timer_generation = 0
      @accepted_generation = 0
      @pending_generation = 0
      @dirty = false
      @handoff_in_progress = false
      @handoff_target_model = nil
      @scene_corrupt_cycles = 0
      @scene_write_fail_cycles = 0
      @scene_restart_cycles = 0
      @request_epoch = 0
      @awaiting_cancel_exit = nil
      @connection_generation = 0
      @generation = 0
      @mesh_cache = {}
      @material_epoch = 0
      @export_hashes = {}
      @layer_observer = LayerChanges.new
      @connection_wanted = false
      @minecraft_online = false
      @next_health = Time.at(0)
      @status_fail_streak = 0
      @health_fail_streak = 0
      @pending_fail_streak = 0
      @pending_retry_paused = false
      @busy_since = nil
      @busy_escape_at = nil
      @processing_job_since = nil
      @cleared_stale_job_ids = {}
      @settings_fingerprint = nil
      @auto_relaunch_at = nil
      @scale = Float(Sketchup.read_default('SU2MC', 'scale', 1.0)) rescue 1.0
      @scale = 1.0 unless @scale.finite? && @scale.between?(0.01, 100)
      @block = Sketchup.read_default('SU2MC', 'block', 'minecraft:white_concrete')
      @mode = Sketchup.read_default('SU2MC', 'mode', 'single')
      @palette = normalize_palette(Sketchup.read_default('SU2MC', 'palette', 'all')) || 'all'
      @mode = 'single' unless %w[single color].include?(@mode)
      @exclude_falling = read_bool_default('exclude_falling', true)
      @exclude_fluid = read_bool_default('exclude_fluid', true)
      @material_observer = MaterialChanges.new
      @color_matches = []
      @palette_categories = []
      @candidate_count = nil
      @origin = [0.0, 0.0, 0.0]
      @minecraft_anchor = nil
      @build_min_y = nil
      @build_max_y = nil
      @last_clip_report_revision = nil
      @sync_stage = nil
      @sync_stage_started_at = nil
      @sync_last_progress_at = nil
      @sync_progress_token = nil
      @sync_stall_warned = false
      @starting = false
      @core_ready = false
      # E30-B-R01: do not overload Engine.ready as "HTTP connected".
      @core_connected = false
      @scene_ready = false
      @storage_fault = false
      # Soft disconnect: single status timeout ≠ Core dead (large-model lock wait).
      @status_fail_streak = 0
      @auto_relaunch_at = nil
      @status_sticky_until = nil
      @revision = 0
      @replace = true
      @color_hashes = {}; @mesh_hashes = {}
      @instance_hashes = {}
      @roots = []
      @scope = 'model'
      @watched_entities = []
      @geometry_observer = GeometryChanges.new
      @observer = Changes.new
      @app_observer = AppLifecycle.new
      @document_token = nil
      @pending_document_token = nil
      # D5-R10 / D15-01: nil fail-closed; send only when :ready_to_resume (or recovery sets wait_*).
      @pending_mode = nil
      @paused_auto_for_document = false
      @pairing_path = File.join(ENV.fetch('USERPROFILE', Dir.home), '.su2mc', 'connection.json')
      begin
        Sketchup.add_observer(@app_observer)
      rescue StandardError
        # Older SketchUp builds without AppObserver registration — active_model checks remain.
      end
      commands = [
        ['设置与连接', 'panel', proc { show_panel }],
        ['启动并连接', 'connect', proc { start_service }],
        ['同步到 Minecraft', 'sync', proc { manual_sync_active! }]
      ]
      menu = UI.menu('Extensions').add_submenu('SU2MC')
      @toolbar = UI::Toolbar.new('SU2MC')
      @commands = {}
      commands.each do |label, icon, action|
        command = UI::Command.new(label, &action)
        command.tooltip = "SU2MC · #{label}"
        command.status_bar_text = label
        command.small_icon = File.join(__dir__, 'icons', "#{icon}.svg")
        command.large_icon = command.small_icon
        @commands[icon] = command
        menu.add_item(command)
        @toolbar.add_item(command)
      end
      @toolbar.get_last_state == TB_NEVER_SHOWN ? @toolbar.show : @toolbar.restore
      @health_timer = start_timer!(1, true) do
        check_sync_stall!
        poll_health
        # PERF-05: wire auto sync + deferred retry onto the existing 1s health timer.
        auto_sync_tick!
      end
      @timer = nil
      load_stable_swatches
      install_stable_materials
    end

    # Extension disable/uninstall/quit: stop timers and detach observers so SketchUp
    # does not keep invoking Ruby after the RBZ is torn down (common BugSplat cause).
    def shutdown!
      return if @shutdown
      @shutdown = true
      @connection_wanted = false
      @auto_wanted = false
      @auto = false
      @starting = false
      @exporting = false
      @busy = false
      @handoff_in_progress = false
      @timer_generation = (@timer_generation || 0) + 1
      @request_epoch = @request_epoch.to_i + 1
      begin
        @request.cancel if @request
      rescue StandardError
      end
      @request = nil
      stop_all_timers!
      begin
        abort_export_timer!(reason: :user_cancel)
      rescue StandardError
      end
      begin
        unbind_model_observers(@model) if @model
      rescue StandardError
      end
      begin
        Sketchup.remove_observer(@app_observer) if @app_observer
      rescue StandardError
      end
      begin
        @dialog.close if @dialog
      rescue StandardError
      end
      @dialog = nil
      # Leave Core running: Minecraft may still hold the same pairing.
      nil
    end

    def shut_down?
      !!@shutdown
    end

    def start_timer!(seconds, repeat = false, &block)
      return nil if @shutdown
      id = UI.start_timer(seconds, repeat) do
        next if @shutdown
        block.call
      end
      (@timer_ids ||= []) << id if id
      id
    rescue StandardError
      nil
    end

    def stop_timer_id!(id)
      return nil if id.nil?
      begin
        UI.stop_timer(id)
      rescue StandardError
      end
      @timer_ids&.delete(id)
      nil
    end

    def stop_all_timers!
      ids = []
      ids << @health_timer if @health_timer
      ids << @timer if @timer
      ids << @export_timer if @export_timer
      ids.concat(Array(@timer_ids))
      ids.compact.uniq.each do |id|
        begin
          UI.stop_timer(id)
        rescue StandardError
        end
      end
      @health_timer = nil
      @timer = nil
      @export_timer = nil
      @timer_ids = []
    end

    def material_changed
      return if @importing
      @material_epoch = (@material_epoch || 0) + 1
      changed
    end

    def mesh_cache_key(entities)
      parent = entities.parent
      parent.is_a?(Sketchup::Model) ? 'model-geometry' : "definition-#{parent.persistent_id}"
    end

    def geometry_changed(entities, entity = nil)
      return if @shutdown
      return if @importing
      begin
        parent = entities&.parent
        model = parent.is_a?(Sketchup::Model) ? parent : parent&.model
      rescue StandardError
        model = nil
      end
      # D4-R10: fail-closed — unknown/invalid source must not fall back to @model.
      return unless DocumentLifecycle.observer_event_allowed?(
        @document_token, DocumentLifecycle.document_token(model)
      )
      # Moving/adding an instance does not change its parent's direct face mesh.
      unless entity.is_a?(Sketchup::Group) || entity.is_a?(Sketchup::ComponentInstance)
        bump_mesh_cache!(mesh_cache_key(entities))
      end
      changed
    end

    # D4-R19: local key delete must not expire sibling definitions.
    def bump_mesh_cache!(key = nil)
      if key && @mesh_cache
        @mesh_cache.delete(key)
      else
        @mesh_cache_epoch = (@mesh_cache_epoch || 0) + 1
        @mesh_cache&.clear
      end
    end

    def changed(invalidate: false)
      return if @importing
      bump_mesh_cache! if invalidate
      @generation += 1
      @dirty = true
      @last_change = Time.now
    end

    def auto_pause_reasons
      @auto_pause_reasons ||= Set.new
    end

    def auto_admission_ok?
      DocumentLifecycle.auto_admission_ok?(
        auto_wanted: @auto_wanted,
        document_active: !!(@model && Sketchup.active_model.equal?(@model) && !@paused_auto_for_document),
        storage_fault: !!@storage_fault,
        pause_reasons: auto_pause_reasons
      )
    end
    alias auto_effective_now? auto_admission_ok?

    # D4-R25: production timer + harness share this body.
    def auto_sync_tick!
      return if @shutdown
      return if @handoff_in_progress
      clear_stale_processing_job!
      return if @processing_job || @busy || @exporting || @starting
      return unless @model && @model.equal?(Sketchup.active_model)
      return if Time.now < (@retry_at || Time.at(0))
      if @pending && pending_continuation_ok?
        # R-1: timer-driven pending resend needs budget / auto; do not spin forever.
        return unless pending_timer_retry_allowed?
        return send_pending
      end
      quiet = @sync_quiet_s || 0.35
      if auto_admission_ok? && @dirty && !@pending &&
          Time.now - (@last_change || Time.at(0)) >= quiet
        sync_now(job: begin_sync_job(:automatic))
      end
    end

    # R-1: auto-wanted always retries; manual only gets 3 budgeted retries then stops.
    def pending_timer_retry_allowed?
      return false if @pending_retry_paused
      return true if @auto_wanted
      streak = @pending_fail_streak.to_i
      streak >= 1 && streak < 3
    end

    def note_pending_retry_failure!(reason: nil)
      @pending_fail_streak = @pending_fail_streak.to_i + 1
      delays = [5, 15, 45]
      if @pending_fail_streak >= 3
        @pending_retry_paused = true
        @retry_at = Time.at(0)
        tip = reason.to_s.empty? ? '' : "（#{reason}）"
        report("同步自动重试已达上限（3 次）#{tip}。请点「取消并重来」或菜单「启动并连接」。")
      else
        delay = delays[@pending_fail_streak - 1] || 45
        @retry_at = Time.now + delay
      end
    end

    def clear_pending_retry_budget!
      @pending_fail_streak = 0
      @pending_retry_paused = false
    end

    # R-5: drop a stuck processing_job so the panel can reconnect.
    def clear_stale_processing_job!
      return unless @processing_job
      started = @processing_job_since
      return unless started && (Time.now - started) >= 180
      stale_id = @processing_job
      @cleared_stale_job_ids[stale_id] = true if stale_id
      @processing_job = nil
      @processing_job_since = nil
      @busy_escape_at = nil
      report('后台计算状态超时已清除，可重新连接或同步。')
    end

    def settings_sync_fingerprint
      [@scale, @block, @mode, @palette, !!@exclude_falling, !!@exclude_fluid]
    end

    def pending_continuation_ok?
      return false if @pending.nil?
      refresh_pending_mode_from_pauses!
      active_token = DocumentLifecycle.document_token(Sketchup.active_model)
      pending_token = @pending_document_token ||
                      (@pending[0].is_a?(Hash) ? @pending[0]['document_token'] : nil)
      DocumentLifecycle.pending_continuation_ok?(
        bound_token: @document_token,
        pending_token: pending_token,
        active_token: active_token,
        user_cancel: !!@sync_abort,
        document_pause: !!@document_paused,
        storage_fault: !!@storage_fault,
        pause_reasons: auto_pause_reasons,
        pending_mode: @pending_mode
      )
    end

    def refresh_pending_mode_from_pauses!
      return unless @pending
      if DocumentLifecycle.pending_manual_resume_blocking?(auto_pause_reasons)
        @pending_mode = :manual_resume_required
      elsif @pending_mode == :manual_resume_required
        # D5-R16: manual auth ≠ Core continuation — requery before send_pending.
        @pending_mode = :wait_reconcile
      end
    end

    def recompute_auto_effective!
      @auto = auto_admission_ok?
      update_auto_command if respond_to?(:update_auto_command, true)
    end

    def pause_auto!(reason)
      auto_pause_reasons.add(reason)
      @auto = false
      update_auto_command if respond_to?(:update_auto_command, true)
    end

    # Back-compat for recovery paths that called pause_auto_effective!.
    def pause_auto_effective!(reason = :recovery_budget_exhausted)
      pause_auto!(reason)
    end

    def clear_auto_pause!(reason = nil)
      if reason.nil?
        auto_pause_reasons.clear
      else
        auto_pause_reasons.delete(reason)
      end
      recompute_auto_effective!
    end

    def capture_continuation_id(extra = {})
      pending = @pending
      {
        document_token: @document_token,
        connection_generation: @connection_generation || 0,
        request_id: (@upload_id || (pending && pending[0].is_a?(Hash) && pending[0]['request_id'])),
        pending_object_id: pending && pending.object_id,
        timer_generation: @timer_generation || 0
      }.merge(extra)
    end

    def continuation_current?(snap)
      return false unless snap.is_a?(Hash)
      return false unless snap[:document_token] == @document_token
      return false unless snap[:connection_generation].to_i == (@connection_generation || 0).to_i
      return false unless snap[:timer_generation].to_i == (@timer_generation || 0).to_i
      if snap[:pending_object_id]
        return false unless @pending && @pending.object_id == snap[:pending_object_id]
      end
      if snap[:request_id]
        live = @upload_id || (@pending && @pending[0].is_a?(Hash) && @pending[0]['request_id'])
        return false unless live.to_s == snap[:request_id].to_s
      end
      true
    end

    def schedule_continuation(delay, snap = nil, &block)
      return if @shutdown
      snap ||= capture_continuation_id
      start_timer!(delay, false) do
        next unless continuation_current?(snap)
        block.call
      end
    end

    def pending_stage_now
      if @exporting then :exporting
      elsif @upload_id && @pending then :uploading
      elsif @processing_job then :computing
      elsif @pending then :building_pending
      else :idle
      end
    end

    def apply_pending_switch_action!(action, document_pause: false)
      case action
      when :cancel_local
        abort_export_timer!(reason: document_pause ? :document_pause : :user_cancel)
        @pending = nil
        @pending_document_token = nil
        @pending_mode = nil
        @pending_generation = 0
        @upload_id = nil
        @upload_text = nil
        @upload_index = 0
      when :stop_segments_keep_identity, :keep_for_reconcile
        abort_export_timer!(reason: :document_pause)
      when :core_cancel_then_wait
        abort_export_timer!(reason: :document_pause)
        # Keep session/request identity; Core cancel + status poll finish handoff.
      end
    end

    def observe_model_event(model)
      return if @shutdown
      return unless DocumentLifecycle.observer_event_allowed?(@document_token, DocumentLifecycle.document_token(model))
      yield
    end

    def observe_materials_event(materials)
      return if @shutdown
      model = @model
      return unless model && materials.equal?(model.materials)
      return unless DocumentLifecycle.observer_event_allowed?(@document_token, DocumentLifecycle.document_token(model))
      yield
    end

    def observe_layers_event(layers)
      return if @shutdown
      model = @model
      return unless model && layers.equal?(model.layers)
      return unless DocumentLifecycle.observer_event_allowed?(@document_token, DocumentLifecycle.document_token(model))
      yield
    end

    def handle_app_document_event(_kind, model)
      return if @shutdown
      return if model.nil?
      token = DocumentLifecycle.document_token(model)
      if @document_token && token != @document_token
        leave_bound_document!(model)
      elsif @document_token && token == @document_token
        resume_bound_document_if_active!
      end
      refresh if @dialog && @dialog.visible?
    end

    def leave_bound_document!(active_model)
      was_exporting = !!@exporting
      action = DocumentLifecycle.pending_action_on_document_switch(pending_stage_now, handoff: false)
      apply_pending_switch_action!(action, document_pause: true)
      # D4-R21: aborted export must remain unsynced.
      @dirty = true if was_exporting || (@generation.to_i != @accepted_generation.to_i)
      state = DocumentLifecycle.on_leave_bound_document(
        {
          auto_wanted: @auto_wanted,
          dirty: @dirty,
          paused_auto_for_document: @paused_auto_for_document,
          auto_pause_reasons: auto_pause_reasons
        }
      )
      @auto_wanted = state[:auto_wanted]
      @dirty = state[:dirty]
      @paused_auto_for_document = state[:paused_auto_for_document]
      @auto_pause_reasons = DocumentLifecycle.normalize_pause_reasons(state[:auto_pause_reasons])
      @document_paused = true
      recompute_auto_effective!
      report('同步已暂停：请切回已绑定的 SketchUp 文档。') unless active_model.equal?(@model)
    end

    def resume_bound_document_if_active!
      return unless @model && Sketchup.active_model.equal?(@model)
      state = DocumentLifecycle.on_return_bound_document(
        {
          auto_wanted: @auto_wanted,
          paused_auto_for_document: @paused_auto_for_document,
          auto_pause_reasons: auto_pause_reasons
        },
        connection_wanted: !!@connection_wanted,
        storage_fault: !!@storage_fault,
        document_active: true
      )
      @auto_wanted = state[:auto_wanted]
      @paused_auto_for_document = state[:paused_auto_for_document]
      @auto_pause_reasons = DocumentLifecycle.normalize_pause_reasons(state[:auto_pause_reasons])
      @document_paused = false
      recompute_auto_effective!
      # D4-R16/R25: resume kept pending only when continuation admission allows.
      if @pending && pending_continuation_ok?
        schedule_continuation(0.01) { send_pending if @pending && pending_continuation_ok? }
      end
    end

    # reason: :user_cancel (sticky) | :document_pause (cleared on resume)
    def abort_export_timer!(reason: :user_cancel)
      was_exporting = !!@exporting
      if @export_timer
        stop_timer_id!(@export_timer)
        @export_timer = nil
      end
      @exporting = false
      @export_model = nil
      # R12-02: cancel/pause must not leave a skip-roots note for the next sync.
      @skip_roots_note = nil
      if was_exporting || @pending
        if reason == :document_pause
          @document_paused = true
        else
          @sync_abort = true
        end
      end
      clear_sync_stage if respond_to?(:clear_sync_stage, true)
    end

    def read_bool_default(key, default)
      value = Sketchup.read_default('SU2MC', key, default)
      value == true || value == 1 || value.to_s == '1' || value.to_s.downcase == 'true'
    end

    def coerce_bool(value)
      value == true || value == 1 || value.to_s == '1' || value.to_s.downcase == 'true'
    end

    def exclude_flags
      flags = []
      flags << 'falling' if @exclude_falling
      flags << 'fluid' if @exclude_fluid
      flags
    end

    def normalize_palette(value)
      items = if value.is_a?(Array)
                value.map(&:to_s)
              else
                value.to_s.split(',')
              end
      items = items.map(&:strip).reject(&:empty?).uniq
      return nil if items.empty?
      return 'all' if items.any? { |id| %w[all full_cube stable].include?(id) }
      return nil unless items.all? { |id| CONCRETE_PALETTE_CATEGORIES.include?(id) }
      return 'all' if items.length == CONCRETE_PALETTE_CATEGORIES.length
      items.sort.join(',')
    end

    def palette_families(value = @palette)
      normalized = normalize_palette(value) || 'all'
      normalized == 'all' ? ['all'] : normalized.split(',')
    end

    def palette_summary_label(value = @palette)
      normalized = normalize_palette(value) || 'all'
      return '全部安全材质' if normalized == 'all'
      "已选 #{normalized.split(',').length} 类材质"
    end

    def apply_settings(scale, block, mode, palette, exclude_falling = @exclude_falling, exclude_fluid = @exclude_fluid, announce: true)
      number = Float(scale) rescue 0
      falling = coerce_bool(exclude_falling)
      fluid = coerce_bool(exclude_fluid)
      normalized_palette = normalize_palette(palette)
      unless %w[single color].include?(mode) && normalized_palette && number.between?(0.01, 100) && block.to_s.match?(/\Aminecraft:[a-z_]+\z/)
        report('比例必须为 0.01–100 方块/米；请检查输出模式与颜色候选。')
        return false
      end
      changed_settings = @scale != number || @block != block || @mode != mode || @palette != normalized_palette ||
                         @exclude_falling != falling || @exclude_fluid != fluid
      @scale = number; @block = block; @mode = mode; @palette = normalized_palette
      @exclude_falling = falling; @exclude_fluid = fluid
      Sketchup.write_default('SU2MC', 'scale', @scale)
      Sketchup.write_default('SU2MC', 'block', @block)
      Sketchup.write_default('SU2MC', 'mode', @mode)
      Sketchup.write_default('SU2MC', 'palette', @palette)
      Sketchup.write_default('SU2MC', 'exclude_falling', @exclude_falling ? '1' : '0')
      Sketchup.write_default('SU2MC', 'exclude_fluid', @exclude_fluid ? '1' : '0')
      if changed_settings
        # Force material_rgb re-sample (texture averages) and rebuild desired blocks.
        @material_epoch = (@material_epoch || 0) + 1
        changed
        @status = mode == 'color' ? "已启用材质颜色映射（#{palette_summary_label(@palette)}）。" : '已启用单一方块输出。'
      elsif announce
        @status = '设置未变化。'
      end
      refresh if announce || changed_settings
      true
    end

    def confirm_update(action, selection: false)
      point = @minecraft_anchor ? @minecraft_anchor.join(', ') : '尚未设置，连接后确定'
      mode_label = @mode == 'color' ? "材质颜色映射 · #{palette_summary_label(@palette)}" : "单一方块 · #{@block}"
      message = "#{action}？\n\n将向 Minecraft 世界生成方块。\n参考点：#{point}\n比例：#{@scale} 方块 / 米\n输出：#{mode_label}\n已有非空气方块会跳过；可在游戏中撤销最近一次新增。"
      height_note = height_clip_warning_for_sync(selection: selection)
      message = "#{message}\n\n#{height_note}" if height_note
      confirmed = UI.messagebox(message, MB_YESNO) == IDYES
      report('已取消更新。') unless confirmed
      confirmed
    end

    # Approximate vertical range from SketchUp bounds (SU Z → MC Y). Exact clip is Core-side.
    def height_clip_warning_for_sync(selection: false)
      return nil unless @minecraft_anchor && !@build_min_y.nil? && !@build_max_y.nil?
      model = Sketchup.active_model
      return nil unless model
      bounds = if selection
                 sel = model.selection.select { |e| e.is_a?(Sketchup::Group) || e.is_a?(Sketchup::ComponentInstance) }
                 return nil if sel.empty?
                 box = sel.first.bounds
                 sel.drop(1).each { |e| box.add(e.bounds) }
                 box
               else
                 model.bounds
               end
      return nil unless bounds && bounds.valid?
      origin_z = (@origin && @origin[2]) || 0.0
      range = SceneUploadRecovery.estimate_mc_y_range(
        anchor_y: @minecraft_anchor[1].to_f,
        scale: @scale.to_f,
        origin_z: origin_z.to_f,
        min_z_m: bounds.min.z * METERS,
        max_z_m: bounds.max.z * METERS
      )
      SceneUploadRecovery.height_clip_confirm_text(
        model_min_y: range[:min_y],
        model_max_y: range[:max_y],
        build_min_y: @build_min_y,
        build_max_y: @build_max_y
      )
    end

    def manual_sync_active!
      model = Sketchup.active_model
      return report('请先打开一个 SketchUp 模型。') unless model
      return manual_update(:model) if @pending
      return report('请先退出组 / 组件编辑后再同步。') unless model.active_path.nil?
      if model.selection.empty?
        manual_update(:model)
      else
        has_sel = model.selection.any? do |entity|
          entity.is_a?(Sketchup::Group) || entity.is_a?(Sketchup::ComponentInstance) || entity.is_a?(Sketchup::Face)
        end
        return report('当前选中的对象不含可同步几何（仅支持组、组件或面）；请重新选择或取消选择以同步整个模型。') unless has_sel
        manual_update(:selection)
      end
    end

    def manual_update(kind)
      return report('正在处理当前模型，请稍候。') if @busy || @exporting || @starting || @handoff_in_progress
      model = Sketchup.active_model
      switching = @model && !@model.equal?(model)
      # D5-R09: same-doc computing still blocks; cross-doc may enter handoff while computing.
      if @processing_job && !switching
        return report('正在处理当前模型，请稍候。')
      end
      if kind == :selection
        return report('请退出组/组件编辑后再同步所选对象。') unless model.active_path.nil?
        has_sel = model.selection.any? do |entity|
          entity.is_a?(Sketchup::Group) || entity.is_a?(Sketchup::ComponentInstance) || entity.is_a?(Sketchup::Face)
        end
        return report('请先选中要同步的对象（支持组、组件或面）。') unless has_sel
      end
      # D4-R26: confirm before bind/handoff so cancel leaves old binding intact.
      return unless confirm_update(
        kind == :selection ? '同步当前所选对象到 Minecraft' : '同步整个模型到 Minecraft',
        selection: kind == :selection
      )
      return unless ensure_bound_document!(model, reason: :bind)
      # Manual continue clears recovery / storage-resume gates.
      apply_recovery_budget_reset!
      clear_auto_pause!(:recovery_budget_exhausted)
      clear_auto_pause!(:storage_resume_required)
      clear_auto_pause!(:export_failed)
      clear_auto_pause!(:compute_failed)
      clear_auto_pause!(:invalid_payload)
      show_panel
      set_progress('正在提取模型')
      begin_sync_job(kind == :selection ? :manual_selection : :manual_full)
      if kind == :selection
        select_roots
      else
        unless @pending
          @scope = 'model'
          @roots = []
          @selected_faces = []
        end
        sync_now(job: @sync_job)
      end
    end

    def begin_sync_job(intent)
      @sync_job = SyncJob.begin_job(
        intent,
        generation: @generation,
        document_token: @document_token
      )
    end

    def clear_sync_job
      @sync_job = nil
    end

    def cancellable?
      !!(@exporting || @pending || @processing_job || @handoff_in_progress)
    end

    def cancel_and_restart
      return report('当前没有进行中的导出或计算可取消。') unless cancellable?
      message = SceneUploadRecovery.cancel_restart_warning
      return report('已继续当前同步。') unless UI.messagebox(message, MB_YESNO) == IDYES

      @sync_abort = true
      @document_paused = false
      # R8-08: invalidate in-flight HTTP callbacks/timeouts so they cannot re-dirty after cancel.
      @request_epoch = @request_epoch.to_i + 1
      if @export_timer
        stop_timer_id!(@export_timer)
        @export_timer = nil
      end
      @exporting = false

      if @request
        begin
          @request.cancel
        rescue StandardError
        end
        @request = nil
      end
      @busy = false

      request_id = SceneUploadRecovery.resolve_cancel_request_id(
        upload_id: @upload_id,
        processing_job: @processing_job,
        pending: @pending
      )
      session = @session || (@pending && @pending[0] && @pending[0]['session_id'])
      cancelled_id = request_id

      # R9-02: if Core was computing, wait for job exit before treating cancel as settled.
      awaiting_compute_exit = !!(@processing_job && cancelled_id && @processing_job == cancelled_id)

      finish_local = lambda do
        reset = SceneUploadRecovery.cancel_resets_incremental_baseline
        @mesh_hashes = reset[:mesh_hashes]
        @instance_hashes = reset[:instance_hashes]
        @color_hashes = reset[:color_hashes]
        @replace = reset[:replace]
        @pending = nil
        @pending_mode = nil
        @pending_document_token = nil
        @pending_generation = nil
        @export_model = nil
        @handoff_in_progress = false
        @handoff_target_model = nil
        @handoff_reason = nil
        @upload_id = nil
        @upload_text = nil
        @upload_index = 0
        @processing_job = nil
        @processing_job_since = nil
        @tracking_import = false
        @progress = nil
        clear_sync_stage
        clear_sync_job
        @dirty = false
        @sync_abort = false
        @user_cancelled_request_id = cancelled_id
        if awaiting_compute_exit && session && cancelled_id
          @awaiting_cancel_exit = SceneUploadRecovery.cancel_wait_identity(
            session_id: session,
            request_id: cancelled_id,
            connection_generation: @connection_generation || 0
          )
          report('正在取消后台计算…世界中已有方块保留。')
        else
          @awaiting_cancel_exit = nil
          report('已取消当前同步；世界中已有方块保留。可再次点同步重来。')
        end
        refresh
      end

      # Run local cleanup synchronously BEFORE sending /v1/scene/cancel so interrupting
      # the cancel HTTP request (e.g. via start_service) can never deadlock @sync_abort = true.
      finish_local.call
      if session && request_id
        body = SceneUploadRecovery.cancel_body(session_id: session, request_id: request_id)
        request('/v1/scene/cancel', body, failure: proc { |error|
          report("本地已停止；取消核心任务时：#{SceneUploadRecovery.failure_text(error)}。可再次点同步重来。")
        }) { |_data| nil }
      end
    end

    def cancel_blocking?
      !@awaiting_cancel_exit.nil?
    end

    def bump_connection_generation!
      @connection_generation = (@connection_generation || 0) + 1
    end

    def clear_cancel_wait!(outcome: nil)
      @awaiting_cancel_exit = nil
      @user_cancelled_request_id = nil
      message = SceneUploadRecovery.cancel_wait_message(outcome)
      report(message) if message
    end

    def settle_cancel_wait!(job:, session_id:, scene_upload: nil)
      decision = SceneUploadRecovery.resolve_cancel_wait(
        @awaiting_cancel_exit,
        job: job,
        session_id: session_id,
        connection_generation: @connection_generation || 0,
        scene_upload: scene_upload
      )
      return decision if decision[:action] != :clear
      if @handoff_in_progress
        clear_cancel_wait!(outcome: decision[:outcome])
        complete_document_handoff!
      else
        clear_cancel_wait!(outcome: decision[:outcome])
      end
      decision
    end

    def set_progress(label, value = nil, total = nil)
      @progress = { label: label, value: value, total: total }
      refresh
    end

    def enter_sync_stage(stage)
      stage = stage.to_s
      now = Time.now
      return if @sync_stage == stage
      @sync_stage = stage
      @sync_stage_started_at = now
      @sync_last_progress_at = now
      @sync_progress_token = nil
      @sync_stall_warned = false
    end

    def note_sync_progress(token = nil)
      return if @sync_stage.nil?
      if !token.nil?
        return if token == @sync_progress_token
        @sync_progress_token = token
      end
      @sync_last_progress_at = Time.now
      @sync_stall_warned = false
    end

    def clear_sync_stage
      @sync_stage = nil
      @sync_stage_started_at = nil
      @sync_last_progress_at = nil
      @sync_progress_token = nil
      @sync_stall_warned = false
    end

    def check_sync_stall!
      return if @shutdown
      hit = SceneUploadRecovery.stall_check(
        stage: @sync_stage,
        last_progress_at: @sync_last_progress_at,
        stage_started_at: @sync_stage_started_at,
        now: Time.now,
        already_warned: @sync_stall_warned
      )
      return unless hit
      @sync_stall_warned = true
      report(hit[:message])
    end

    def toggle_auto
      return report('正在处理，请稍候。') if @busy || @exporting || @starting || @handoff_in_progress
      return unless @auto_wanted || confirm_update('开启自动同步（后续模型变化将自动提交）')
      @auto_wanted = !@auto_wanted
      @paused_auto_for_document = false if @auto_wanted
      show_panel if @auto_wanted
      bind_model(Sketchup.active_model) unless @model
      recompute_auto_effective!
      changed if @auto_wanted
      report(@auto_wanted ? '自动同步已开启；建模操作完成后自动更新。' : '自动同步已关闭。')
    end

    # D4-R26/R28: same-doc rebind preserves replace; cross-doc waits Core terminal.
    def switch_or_rebind_document!(model, reason: :bind)
      return false unless model
      return false if @handoff_in_progress
      switching = @model && !@model.equal?(model)
      first_bind = @model.nil?
      if switching
        action = DocumentLifecycle.pending_action_on_document_switch(pending_stage_now, handoff: true)
        if action == :core_cancel_then_wait && needs_core_handoff_wait?
          return begin_document_handoff!(model, reason: reason)
        end
        unbind_model_observers(@model)
        reset_document_local_state!(reason: reason, handoff: true)
      elsif first_bind
        reset_document_local_state!(reason: reason, handoff: false) if reason == :scope || reason == :roots
      end
      attach_model_observers!(model) if first_bind || switching
      @model = model
      @document_token = DocumentLifecycle.document_token(model)
      ensure_observers!
      # D4-R28 / PERF-04: first bind, true switch, or whole-model scope force full replace.
      # Same-document selection re-sync keeps hash baselines and walks incremental diff.
      if first_bind || switching || reason == :scope
        @replace = true
      end
      true
    end

    def needs_core_handoff_wait?
      return false if @pending.nil? && @processing_job.nil?
      rid = SceneUploadRecovery.resolve_cancel_request_id(
        upload_id: @upload_id, processing_job: @processing_job, pending: @pending
      )
      !!(@session && rid)
    end

    # Confirm already obtained by caller. Parks old identity until Core terminal.
    def begin_document_handoff!(new_model, reason: :bind)
      return false unless new_model
      return false if @handoff_in_progress
      session = @session
      request_id = SceneUploadRecovery.resolve_cancel_request_id(
        upload_id: @upload_id, processing_job: @processing_job, pending: @pending
      )
      @handoff_in_progress = true
      @handoff_target_model = new_model
      @handoff_reason = reason
      @timer_generation = (@timer_generation || 0) + 1
      abort_export_timer!(reason: :document_pause)
      @request_epoch = @request_epoch.to_i + 1
      if @request
        begin
          @request.cancel
        rescue StandardError
        end
        @request = nil
      end
      @busy = false
      finish = proc do
        complete_document_handoff!
      end
      if session && request_id
        @awaiting_cancel_exit = SceneUploadRecovery.cancel_wait_identity(
          session_id: session,
          request_id: request_id,
          connection_generation: @connection_generation || 0
        )
        body = SceneUploadRecovery.cancel_body(session_id: session, request_id: request_id)
        request('/v1/scene/cancel', body, failure: proc { |_error|
          # Still wait status / force-complete after cancel transport failure.
          report('文档交接：取消请求未确认，等待核心终态…')
          @next_health = Time.at(0)
          schedule_continuation(0.2) { poll_health }
        }) do |_data|
          report('文档交接：已请求取消旧事务，等待核心终态…')
          @next_health = Time.at(0)
          schedule_continuation(0.05) { poll_health }
        end
      else
        finish.call
      end
      false
    end

    def complete_document_handoff!
      return unless @handoff_in_progress
      target = @handoff_target_model
      reason = @handoff_reason || :bind
      @handoff_in_progress = false
      @handoff_target_model = nil
      @handoff_reason = nil
      @awaiting_cancel_exit = nil
      return unless target && (!target.respond_to?(:valid?) || target.valid?)
      old = @model
      unbind_model_observers(old) if old
      reset_document_local_state!(reason: reason, handoff: true)
      attach_model_observers!(target)
      @model = target
      @document_token = DocumentLifecycle.document_token(target)
      ensure_observers!
      @replace = true
      report('文档绑定已切换；旧事务已安全终止。')
      true
    end

    def ensure_bound_document!(model, reason: :bind)
      return false unless model
      switching = @model && !@model.equal?(model)
      if switching && needs_core_handoff_wait?
        begin_document_handoff!(model, reason: reason)
        report('正在安全结束旧文档同步，请稍候再同步。')
        return false
      end
      switch_or_rebind_document!(model, reason: reason)
    end

    def bind_model(model)
      switch_or_rebind_document!(model, reason: :bind)
    end

    def observer_attach_ok?(result)
      result != false
    end

    def attach_model_observers!(model)
      @observer_attach ||= { model: false, materials: false, layers: false, entities: false }
      unless @observer_attach[:model]
        begin
          ok = observer_attach_ok?(model.add_observer(@observer))
          @observer_attach[:model] = ok
        rescue StandardError
          @observer_attach[:model] = false
        end
      end
      unless @observer_attach[:materials]
        begin
          ok = observer_attach_ok?(model.materials.add_observer(@material_observer))
          @observer_attach[:materials] = ok
        rescue StandardError
          @observer_attach[:materials] = false
        end
      end
      unless @observer_attach[:layers]
        begin
          ok = observer_attach_ok?(model.layers.add_observer(@layer_observer))
          @observer_attach[:layers] = ok
        rescue StandardError
          @observer_attach[:layers] = false
        end
      end
    end

    def ensure_observers!
      return unless @model
      attach_model_observers!(@model)
      coverage = watch_geometry
      ok = @observer_attach[:model] && @observer_attach[:materials] && @observer_attach[:layers]
      ok &&= coverage[:complete]
      unless ok
        # Incomplete listeners → do not trust mesh cache.
        bump_mesh_cache!
      end
      ok
    end

    def unbind_model_observers(model)
      return unless model
      begin
        model.remove_observer(@observer)
      rescue StandardError
      end
      begin
        model.materials.remove_observer(@material_observer)
      rescue StandardError
      end
      begin
        model.layers.remove_observer(@layer_observer)
      rescue StandardError
      end
      Array(@watched_entities).each do |entities|
        begin
          entities.remove_observer(@geometry_observer)
        rescue StandardError
        end
      end
      @watched_entities = Set.new
      @observer_attach = { model: false, materials: false, layers: false, entities: false }
    end

    def reset_document_local_state!(reason: :bind, handoff: false)
      reset = DocumentLifecycle.document_local_reset
      action = DocumentLifecycle.pending_action_on_document_switch(pending_stage_now, handoff: handoff)
      # R17 handoff: bump timer generation so old retry timers cannot touch new pending.
      @timer_generation = (@timer_generation || 0) + 1 if handoff
      apply_pending_switch_action!(action, document_pause: reason != :user_cancel)
      # After handoff cancel, ensure no orphan pending under new identity.
      if handoff
        @pending = nil
        @pending_mode = nil
        @pending_document_token = nil
        @pending_generation = nil
        @upload_id = nil
        @upload_text = nil
        @upload_index = 0
        @processing_job = nil
        @processing_job_since = nil
        @document_paused = false
      end
      @material_paint_cache = nil
      @material_paint_cache_epoch = nil
      @mesh_cache = reset[:mesh_cache]
      @mesh_hashes = reset[:mesh_hashes]
      @instance_hashes = reset[:instance_hashes]
      @color_hashes = reset[:color_hashes]
      @roots = reset[:roots]
      @sync_job = reset[:sync_job]
      @export_model = reset[:export_model]
      @export_timer = reset[:export_timer]
      @tracking_import = reset[:tracking_import]
      @progress = reset[:progress]
      @sync_stage = reset[:sync_stage]
      @sync_stage_started_at = reset[:sync_stage_started_at]
      @sync_last_progress_at = reset[:sync_last_progress_at]
      @sync_progress_token = reset[:sync_progress_token]
      @sync_stall_warned = reset[:sync_stall_warned]
      @mesh_cache_epoch = reset[:mesh_cache_epoch]
      @replace = true
      # New document must not inherit prior auto authorization (D4-R07).
      # Do not clear recovery/storage/compute pause reasons on document switch (R15).
      @auto_wanted = false
      @paused_auto_for_document = false
      @dirty = false
      auto_pause_reasons.delete(:document_inactive)
      recompute_auto_effective!
    end

    def watch_geometry
      return { live: 0, watched: 0, complete: false } unless @model
      @watched_entities = @watched_entities.is_a?(Set) ? @watched_entities : Set.new(@watched_entities || [])
      live = Set.new
      ([@model.entities] + @model.definitions.map(&:entities)).each do |entities|
        next unless entities
        begin
          valid = entities.respond_to?(:valid?) ? entities.valid? : true
        rescue StandardError
          valid = false
        end
        next unless valid
        live.add(entities)
        next if @watched_entities.include?(entities)
        begin
          ok = observer_attach_ok?(entities.add_observer(@geometry_observer))
          if ok
            @watched_entities.add(entities)
          else
            @observer_attach[:entities] = false
          end
        rescue StandardError
          @observer_attach[:entities] = false
        end
      end
      # Prune stale Entities references after long modeling sessions.
      @watched_entities.keep_if { |entities| live.include?(entities) }
      complete = !live.empty? && live.subset?(@watched_entities)
      @observer_attach[:entities] = complete
      { live: live.length, watched: @watched_entities.length, complete: complete }
    end

    def set_scope(scope)
      return if @busy || @exporting || @starting || @handoff_in_progress
      return unless %w[model selection].include?(scope)
      if scope == 'selection'
        manual_update(:selection)
      else
        # D5-R15: mutate scope/baselines only after bind/handoff succeeds.
        return unless switch_or_rebind_document!(Sketchup.active_model, reason: :scope)
        @scope = 'model'
        @color_hashes = {}; @mesh_hashes = {}; @instance_hashes = {}
        changed
        report('同步范围：整个模型，包括散面和新建对象。')
      end
    end

    def show_panel
      if @dialog && @dialog.visible?
        @dialog.bring_to_front
        return
      end
      @dialog = UI::HtmlDialog.new(dialog_title: 'SU2MC · 模型同步', preferences_key: 'SU2MC.compact.v05',
                                   scrollable: true, resizable: true, width: 400, height: 470,
                                   min_width: 350, min_height: 400,
                                   style: UI::HtmlDialog::STYLE_DIALOG)
      @dialog.set_file(File.join(__dir__, 'panel.html'))
      @dialog.add_action_callback('ready') { |_ctx| refresh }
      @dialog.add_action_callback('connect') { |_ctx| connect }
      @dialog.add_action_callback('start') { |_ctx| start_service }
      @dialog.add_action_callback('python') do |_ctx|
        chosen = UI.openpanel('选择 Python 3.12 的 pythonw.exe', nil, 'EXE|*.exe||')
        Sketchup.write_default('SU2MC', 'python', chosen) if chosen
        report('Python 路径已保存，点击启动并连接。') if chosen
      end
      @dialog.add_action_callback('pairing') do |_ctx|
        chosen = UI.openpanel('选择核心服务 connection.json', File.dirname(@pairing_path), 'JSON|*.json||')
        @pairing_path = chosen if chosen
        connect if chosen
      end
      @dialog.add_action_callback('sync') { |_ctx, scale, block, mode, palette, exclude_falling, exclude_fluid|
        next unless apply_settings(scale, block, mode, palette, exclude_falling, exclude_fluid, announce: false)
        manual_sync_active!
      }
      @dialog.add_action_callback('settings') do |_ctx, scale, block, mode, palette, exclude_falling, exclude_fluid|
        next report('正在处理，请稍候再修改设置。') if @busy || @exporting
        apply_settings(scale, block, mode, palette, exclude_falling, exclude_fluid, announce: true)
      end
      @dialog.add_action_callback('cancel_restart') { |_ctx| cancel_and_restart }
      @dialog.show
    end

    def update_auto_command
      return unless @auto_command
      enabled = !!@auto_wanted
      return if @auto_icon_state == enabled
      icon = File.join(__dir__, 'icons', enabled ? 'auto_on.svg' : 'auto_off.svg')
      @auto_command.small_icon = icon
      @auto_command.large_icon = icon
      label = enabled ? '自动同步：已开启（点击关闭）' : '自动同步：已关闭（点击开启）'
      @auto_command.tooltip = "SU2MC · #{label}"
      @auto_command.status_bar_text = label
      @auto_command.menu_text = label
      @auto_icon_state = enabled
      UI.refresh_toolbars
    end

    def bound_document_label
      return nil unless @model
      return nil if @model.respond_to?(:valid?) && !@model.valid?
      path = @model.respond_to?(:path) ? @model.path.to_s : ''
      return File.basename(path) unless path.empty?
      title = @model.respond_to?(:title) ? @model.title.to_s : ''
      title.empty? ? '未命名模型' : title
    rescue StandardError
      nil
    end

    def refresh
      update_auto_command
      return unless @dialog && @dialog.visible?
      pause_list = auto_pause_reasons.to_a.map(&:to_s)
      busy_now = !!(@busy || @exporting || @starting || @processing_job)
      # S-8: wall-clock deadline — do not depend on refresh advancing @busy_since.
      if busy_now
        @busy_escape_at ||= Time.now + 60
      else
        @busy_escape_at = nil
        @busy_since = nil
      end
      busy_escape = busy_now && @busy_escape_at && Time.now >= @busy_escape_at
      data = { version: VERSION,
               status: @status, auto: !!@auto_wanted, auto_effective: !!@auto,
               auto_pause_reasons: pause_list,
               document_name: bound_document_label,
               scale: @scale, block: @block, mode: @mode, palette: @palette,
               exclude_falling: !!@exclude_falling, exclude_fluid: !!@exclude_fluid,
               roots: @roots.length, revision: @revision,
               busy: busy_now,
               busy_escape: !!busy_escape,
               starting: !!@starting, exporting: !!@exporting,
               cancellable: cancellable?,
               anchor: @minecraft_anchor, origin: @origin,
               core_ready: @core_connected && !@storage_fault,
               core_connected: !!@core_connected, scene_ready: !!@scene_ready,
               storage_fault: !!@storage_fault, computing: !!@processing_job,
               minecraft_online: @minecraft_online, scope: @scope,
               color_matches: @color_matches, palette_categories: @palette_categories, candidate_count: @candidate_count, progress: @progress,
               materials_library: @materials_library_status }
      @dialog.execute_script("window.update(#{JSON.generate(data)})")
    end

    def report(message, sticky_seconds: nil)
      @status = message
      if sticky_seconds
        @status_sticky_until = Time.now + Float(sticky_seconds)
      else
        @status_sticky_until = nil
      end
      Sketchup.status_text = "SU2MC: #{message}"
      refresh
    end

    # Skip ordinary connection chatter while a sticky recovery notice is active.
    def report_unless_sticky(message)
      if @status_sticky_until && Time.now < @status_sticky_until
        refresh
        return
      end
      report(message)
    end

    def request(path, payload = nil, failure: nil, &callback)
      return if @shutdown
      status_probe = (path == '/v1/status')
      local_validation_error = false
      raise '配对文件尚未生成' unless File.file?(@pairing_path)
      pairing = JSON.parse(File.read(@pairing_path, encoding: 'UTF-8'))
      port = Integer(pairing.fetch('port'))
      raise '配对端口无效' unless port.between?(1, 65_535)
      method = payload ? Sketchup::Http::POST : Sketchup::Http::GET
      req = Sketchup::Http::Request.new("http://127.0.0.1:#{port}#{path}", method)
      req.headers = { 'Authorization' => "Bearer #{pairing.fetch('token')}", 'Content-Type' => 'application/json',
                      'X-SU2MC-Client' => 'sketchup' }
      req.body = JSON.generate(payload) if payload
      if payload && req.body.bytesize > 8 * 1024 * 1024
        local_validation_error = true
        raise '单个网络分段过大，请重新提交。'
      end
      @busy = true
      @request = req
      epoch = @request_epoch.to_i
      finished = false
      timeout_timer = nil
      # Status can wait on Core bind/checkpoint under load; 4s was aborting live polls.
      timeout = (path == '/v1/scene/commit' || path.start_with?('/v1/reverse')) ? 60 : (status_probe ? 15 : 10)
      timeout_timer = start_timer!(timeout, false) do
        unless finished
          finished = true
          begin
            req.cancel
          rescue StandardError
          end
          @request = nil if @request.equal?(req)
          next if epoch != @request_epoch.to_i
          @busy = false
          note_core_transport_failure!(soft: status_probe, message: '核心服务响应超时')
          @dirty = true unless status_probe
          note_pending_retry_failure!(reason: '响应超时') unless status_probe
          if failure
            failure.call(SceneUploadRecovery.http_failure(message: '核心服务响应超时'))
          else
            stage = @sync_stage ? SceneUploadRecovery.stage_label(@sync_stage) : nil
            tip = stage ? "（阶段：#{stage}）" : ''
            if status_probe && @status_fail_streak.to_i < 3
              report("服务忙#{tip}，稍后自动重试（连续失败才会断开）。")
            elsif !@pending_retry_paused
              report("服务响应超时#{tip}，保留同步请求并稍后重试。可点「取消并重来」。")
            end
          end
        end
      end
      req.start do |_request, response|
        next if finished
        finished = true
        stop_timer_id!(timeout_timer) if timeout_timer
        @request = nil if @request.equal?(req)
        # R8-08: cancelled/replaced generation — ignore late callback entirely.
        next if epoch != @request_epoch.to_i
        @busy = false
        body = nil
        status_code = nil
        begin
          raise '核心服务尚未响应' unless response && response.status_code >= 100
          status_code = response.status_code
          body = JSON.parse(response.body.to_s)
        rescue StandardError => e
          note_core_transport_failure!(soft: status_probe, message: e.message)
          if failure
            failure.call(SceneUploadRecovery.http_failure(message: e.message))
            refresh if epoch == @request_epoch.to_i
            next
          end
          # Timeout / transport: keep valid request identity (@pending).
          @dirty = true
          note_pending_retry_failure!(reason: e.message) unless status_probe
          report("连接中断: #{e.message}。点击立即同步可重试同一请求。") unless @pending_retry_paused
          refresh if epoch == @request_epoch.to_i
          next
        end
        begin
          if status_code == 200
            clear_core_transport_failures!
            # S-7: status probes must NOT reset pending retry budget — otherwise
            # auto-sync never reaches paused when commit/part keeps failing.
            clear_pending_retry_budget! unless status_probe
            callback.call(body)
          else
            code = body['code'].to_s
            detail = body['error'].to_s
            labeled = code.empty? ? detail : "#{detail} (#{code})"
            if failure
              # Still apply storage-fault gate before caller-specific failure handling.
              if response.status_code == 409 && code == 'RECOVERY_REQUIRED'
                enter_storage_fault!(message: "服务拒绝: #{labeled}。已暂停自动同步。", keep_pending: true)
              end
              failure.call(SceneUploadRecovery.http_failure(
                status: response.status_code, code: code, message: detail
              ))
              next
            end
            if [401, 403, 500].include?(response.status_code)
              set_core_disconnected!
            end
            # E30-B-R03: recovery gate before generic 409 session clear.
            if response.status_code == 409 && code == 'RECOVERY_REQUIRED'
              enter_storage_fault!(message: "服务拒绝: #{labeled}。已暂停自动同步。", keep_pending: true)
              next
            end
            # E27-R03/R06 + R7-03: structured scene codes — never blanket-clear pending on every 409.
            # D14-02: reverse get/ack faults must not wipe the live scene session/pending.
            scene_busy = code == 'SCENE_BUSY' || detail.start_with?('Scene computing; retry')
            restart_zero = response.status_code == 409 &&
                           SceneUploadRecovery.restart_from_zero?(code: code, detail: detail)
            if response.status_code == 409 && code == 'SCENE_WRITE_FAILED'
              handle_scene_write_failed(labeled)
              next
            elsif response.status_code == 409 && code == 'SCENE_STAGING_CORRUPT'
              handle_scene_staging_corrupt(labeled)
              next
            elsif restart_zero
              handle_scene_restart_from_zero(code, labeled)
              next
            elsif response.status_code == 409 && scene_busy
              @dirty = true
              note_pending_retry_failure!(reason: 'Core 忙碌')
              report("服务拒绝: #{labeled}。#{@pending_retry_paused ? '请点取消并重来或启动并连接。' : '稍后按退避重试。'}")
              next
            elsif response.status_code == 409 && SceneUploadRecovery.clears_scene_session_on_409?(path)
              @session = nil
              finalize_upload_terminal!(mode: :clear_pending)
            elsif [400, 413].include?(response.status_code)
              if SceneUploadRecovery.clears_scene_pending_on_client_error?(path)
                finalize_upload_terminal!(mode: :clear_pending)
              end
              @dirty = true
            end
            if response.status_code == 403 && detail.include?('Browser requests')
              @session = nil
              finalize_upload_terminal!(mode: :clear_pending)
              set_core_disconnected!
              @dirty = true
              @retry_at = Time.now + 5
              report('检测到旧核心服务，正在切换到新版…')
              start_timer!(0.1, false) { start_service }
            else
              @dirty = true
              fatal = [400, 413].include?(response.status_code)
              pause_auto!(:invalid_payload) if fatal
              if fatal
                @retry_at = Time.now + 5
              elsif @pending
                note_pending_retry_failure!(reason: labeled)
              else
                @retry_at = Time.now + 5
              end
              report("服务拒绝: #{labeled.empty? ? response.status_code : labeled}。#{fatal ? '请修正模型或设置后重新开启自动同步。' : (@pending_retry_paused ? '请点取消并重来或启动并连接。' : '稍后按退避重试。')}")
            end
          end
        rescue StandardError => e
          report("插件处理响应异常: #{e.message}")
        ensure
          refresh if epoch == @request_epoch.to_i
        end
      end
    rescue StandardError => e
      stop_timer_id!(timeout_timer) if defined?(timeout_timer) && timeout_timer
      @busy = false
      # D16-01: synchronous transport/setup errors must still advance failure streak
      # (but local payload-size validation errors must not falsely mark Core disconnected).
      note_core_transport_failure!(soft: !!status_probe, message: e.message) unless local_validation_error
      return failure.call(SceneUploadRecovery.http_failure(message: e.message)) if failure
      @dirty = true unless status_probe || local_validation_error
      note_pending_retry_failure!(reason: e.message) if @pending && !status_probe && !local_validation_error
      @retry_at = Time.now + 5 if !@pending || status_probe || local_validation_error
      report(local_validation_error ? e.message : "连接失败: #{e.message}。点击启动并连接重试。")
    end

    def poll_health
      return if @shutdown
      # Storage fault / reconcile pending: allow lightweight status; never remint from poll.
      return unless @connection_wanted
      return unless DocumentLifecycle.health_poll_allowed?(
        pending: @pending,
        user_cancel: !!@sync_abort,
        storage_fault: !!@storage_fault,
        exporting: !!@exporting,
        busy: !!@busy,
        starting: !!@starting
      )
      return if Time.now < (@next_health || Time.at(0))
      @next_health = Time.now + 5
      request('/v1/status', failure: proc { |error|
        # Streak already advanced inside request() for /v1/status probes.
        maybe_auto_relaunch_core!(error)
      }) do |data|
        clear_core_transport_failures!
        if data['core_version'] != VERSION
          # Never auto-relaunch every poll — that rewrites connection.json ports and
          # disconnects Minecraft mid bind/batch. One upgrade attempt, then wait for the user.
          if @upgrade_blocked
            report("核心版本 #{data['core_version']} 与插件 #{VERSION} 不匹配；请更新 RBZ 后点击启动并连接。") unless @upgrade_reported
            @upgrade_reported = true
          else
            @starting = true
            launch_service('UPGRADE')
          end
        else
          @upgrade_blocked = false
          @upgrade_reported = false
          accept_status(data, quiet: true)
          receive_reverse(data['reverse_pending']) if data['reverse_pending']
        end
      end
    end

    def clear_core_transport_failures!
      @status_fail_streak = 0
    end
    alias clear_status_failure_streak! clear_core_transport_failures!

    # Soft disconnect for status probes: one slow poll ≠ Core dead.
    # Hard paths (non-status) still disconnect immediately when soft: false.
    def note_core_transport_failure!(soft: false, message: nil)
      if soft
        @status_fail_streak = @status_fail_streak.to_i + 1
        if @status_fail_streak >= 3
          set_core_disconnected!
          tip = message.to_s.empty? ? '' : "：#{message}"
          report("服务未连接#{tip}；每 5 秒自动检测，可点击启动并连接。")
        else
          # Keep @core_connected so UI does not flap; show busy instead of offline.
          report("服务忙（#{@status_fail_streak}/3），保留连接并稍后重试。")
        end
      else
        @status_fail_streak = 3
        set_core_disconnected!
      end
    end

    def note_status_failure!(detail = nil)
      note_core_transport_failure!(soft: true, message: detail)
    end

    # Same-port relaunch only — never rewrite connection.json to a new port from poll.
    def maybe_auto_relaunch_core!(error)
      return if @starting || @exporting
      return if @status_fail_streak.to_i < 3
      return if @auto_relaunch_at && (Time.now - @auto_relaunch_at) < 30
      text = SceneUploadRecovery.failure_text(error)
      return if text.start_with?('HTTP ') # Core answered; not a dead process.
      @auto_relaunch_at = Time.now
      @starting = true
      report('核心服务无响应，正在同端口自动拉起…')
      launch_service(error, prefer_same_port: true)
    end

    def interrupt_inflight_request!
      return unless @busy || @request
      begin
        @request.cancel if @request
      rescue StandardError
      end
      @request = nil
      @busy = false
      @request_epoch = @request_epoch.to_i + 1
    end

    def start_service
      @connection_wanted = true
      # Manual reconnect may cancel an in-flight status/sync instead of refusing.
      interrupt_inflight_request! if @busy && !@exporting && !@starting
      return report('正在启动或处理，请稍候。') if @starting || @exporting
      return report('正在处理，请稍候。') if @busy
      # Normal flow always uses the shared Windows profile, not a stale test file.
      @pairing_path = File.join(ENV.fetch('USERPROFILE', Dir.home), '.su2mc', 'connection.json')
      @starting = true
      @upgrade_blocked = false
      @upgrade_reported = false
      clear_core_transport_failures!
      report('正在检查本机服务…')
      request('/v1/status', failure: proc { |error| launch_service(error, prefer_same_port: true) }) do |data|
        if data['core_version'] != VERSION
          launch_service('UPGRADE')
          next
        end
        @starting = false
        accept_status(data)
      end
    end

    def launch_service(error, prefer_same_port: false)
      text = SceneUploadRecovery.failure_text(error)
      upgrade = text == 'UPGRADE' || text.include?('Browser requests')
      if text.start_with?('HTTP ') && !upgrade
        @starting = false
        return report('服务已响应但版本或配对不匹配；请退出旧核心服务并更新 RBZ，再重试。')
      end
      if upgrade && @upgrade_attempted_at && (Time.now - @upgrade_attempted_at) < 60
        @starting = false
        @upgrade_blocked = true
        return report("核心升级仍未完成（插件 #{VERSION}）。请确认 RBZ 已更新并结束旧 python 核心进程后再试。")
      end
      port = 28761
      if File.file?(@pairing_path)
        port = Integer(JSON.parse(File.read(@pairing_path))['port']) rescue 28761
      end
      if upgrade
        @upgrade_attempted_at = Time.now
        port = Service.available_port
      elsif !Service.port_available?(port)
        if prefer_same_port
          # Do not steal connection.json / break MC by hopping ports. Wait for the listener.
          @starting = false
          return report("配对端口 #{port} 仍被占用；等待其恢复或结束旧核心进程后再点启动并连接。")
        end
        # Manual legacy path: occupied port forces a new listener (MC must rebind).
        old_port = port
        port = Service.available_port
        report("配对端口 #{old_port} 被占用，已改用端口 #{port}。")
      end
      Service.launch(port)
      @startup_deadline = Time.now + 60
      report('正在后台启动本机服务…')
      wait_for_service
    rescue StandardError => e
      @starting = false
      report("启动失败：#{e.message}")
    end

    def wait_for_service
      return if @shutdown
      start_timer!(0.5, false) do
        request('/v1/status', failure: proc { |error|
          if Time.now < @startup_deadline
            wait_for_service
          else
            @starting = false
            report('启动未成功。检查高级设置中的 Python 路径及用户目录 .su2mc/core.log。')
          end
        }) do |data|
          if data['starting']
            if Time.now < @startup_deadline
              report('本机服务正在恢复上次同步状态…')
              wait_for_service
            else
              @starting = false
              report('本机服务恢复状态超时。请稍后点击“重新连接”，或查看 .su2mc/core.log。')
            end
            next
          end
          @starting = false
          if data['core_version'] != VERSION
            @upgrade_blocked = true
            report("已启动核心 #{data['core_version']}，但插件需要 #{VERSION}。请安装匹配的 RBZ，勿反复重启核心。")
            next
          end
          @upgrade_blocked = false
          @upgrade_reported = false
          accept_status(data)
        end
      end
    end

    def connect(&after)
      @connection_wanted = true
      if @busy || @exporting || @starting
        clear_sync_job if after
        return
      end
      request('/v1/status', failure: proc { |_error|
        clear_sync_job
        report('服务响应失败，手动同步授权已取消；请重试。')
      }) do |data|
        if data['core_version'] != VERSION
          clear_sync_job
          @starting = true
          launch_service('UPGRADE')
          next
        end
        accept_status(data, &after)
      end
    end

    def apply_binding_session_change!(binding, data)
      return if @session == binding['session_id']
      bump_connection_generation!
      settle_cancel_wait!(job: data['scene_job'], session_id: binding['session_id'])
      @processing_job = nil
      @processing_job_since = nil
      @tracking_import = false
      @progress = nil
      clear_sync_stage
      @session = binding['session_id']
      @color_hashes = {}
      @mesh_hashes = {}
      @instance_hashes = {}
      @pending = nil
      @pending_mode = nil
      @replace = true
      @last_clip_report_revision = nil
    end

    def sync_blocked_by_storage?
      return false unless @storage_fault
      report('Core 存储异常 · 需要恢复连接。已暂停同步；模型与建筑保留。')
      true
    end

    # Derived readiness: HTTP connected and not in storage fault.
    def refresh_core_ready!
      @core_ready = !!@core_connected && !@storage_fault
    end

    def set_core_disconnected!(minecraft_offline: true)
      @core_connected = false
      @minecraft_online = false if minecraft_offline
      refresh_core_ready!
    end

    def enter_storage_fault!(message: nil, keep_pending: true)
      @storage_fault = true
      pause_auto!(:storage_fault)
      unless keep_pending
        @pending = nil
        @pending_mode = nil
        @pending_document_token = nil
      end
      refresh_core_ready!
      text = message.to_s
      text = 'Core 存储异常 · 需要恢复连接。已暂停同步；模型与建筑保留。' if text.empty?
      report(text)
    end

    def accept_status(data, quiet: false, &after)
        was_connected = @core_connected
        previous_session = @session
        previous_online = @minecraft_online
        previous_fault = @storage_fault
        @connection_wanted = true
        recovery_error = data['recovery_error'].to_s
        wal_blocked = data['wal_append_blocked'] == true ||
                      recovery_error.downcase.include?('append_blocked')
        # E30-B-R01: HTTP connected ≠ Engine.ready (scene dispatchable).
        @core_connected = true
        @scene_ready = data.key?('ready') ? !!data['ready'] : false
        fault_from_status = !recovery_error.empty? || wal_blocked
        @storage_fault = fault_from_status
        refresh_core_ready!
        @minecraft_online = data.fetch('minecraft_online', true)
        @color_matches = data['color_matches'] || []
        @palette_categories = data['palette_categories'] || []
        @candidate_count = data['candidate_count']
        # D4-R15: clearing storage fault requires manual resume; do not auto-upload.
        if previous_fault && !@storage_fault
          auto_pause_reasons.delete(:storage_fault)
          pause_auto!(:storage_resume_required)
        end
        binding = data['binding']
        if binding.nil?
          bump_connection_generation!
          settle_cancel_wait!(job: nil, session_id: nil)
          clear_sync_job
          clear_sync_stage
          @minecraft_anchor = nil
          @build_min_y = nil
          @build_max_y = nil
          @session = nil
          finalize_upload_terminal!(mode: :clear_pending)
          # Keep storage_fault when Core still reports recovery/WAL block without a binding.
          @storage_fault = fault_from_status
          @scene_ready = false
          refresh_core_ready!
          @retry_at = Time.now + 2
          if @storage_fault
            return report('Core 存储异常 · 需要恢复；Minecraft 参考点尚未绑定。')
          end
          return report('服务已启动；在 Minecraft 用同步工具右键一个方块设置参考点。')
        end
        # Session lifecycle always before pending reconcile & recovery UI (even under storage_fault).
        apply_binding_session_change!(binding, data)
        # D4-R16/R27: reconcile pending on any status poll (not only after storage fault).
        if @pending && !@handoff_in_progress
          refresh_pending_mode_from_pauses!
          decision = SceneUploadRecovery.pending_safe_after_recovery?(
            pending: @pending,
            session_id: binding['session_id'] || @session,
            core_revision: data.key?('revision') ? data['revision'] : @revision,
            scene_upload: data['scene_upload'].is_a?(Hash) ? data['scene_upload'] : nil,
            staging_status: data['staging_status'],
            scene_job: data['scene_job'],
            client_upload_index: @upload_index,
            storage_fault: !!@storage_fault
          )
          # D5-R10: manual_resume_required → status read-only (no remint / budget burn).
          if DocumentLifecycle.pending_mode_status_readonly?(@pending_mode)
            action = decision && decision[:action]
            if %i[restart_from_zero cancel_then_remint clear_and_reexport clear_pending].include?(action)
              decision = { safe: false, action: :hold_storage_fault, reason: 'manual_resume_required' }
            end
          end
          apply_pending_recovery_decision!(decision)
        end
        if @revision != data['revision'] && @pending.nil? && @session == binding['session_id']
          @color_hashes = {}; @mesh_hashes = {}; @instance_hashes = {}; @replace = true
        end
        changed if @session != previous_session
        @revision = data['revision'] if data.key?('revision')
        @build_min_y = data.key?('build_min_y') ? data['build_min_y'] : @build_min_y
        @build_max_y = data.key?('build_max_y') ? data['build_max_y'] : @build_max_y
        @minecraft_anchor = binding['anchor']
        if @storage_fault
          pause_auto!(:storage_fault)
          clear_sync_stage if @tracking_import
          @tracking_import = false
          detail = recovery_error.empty? ? 'wal_append_blocked' : recovery_error
          report("Core 存储异常 · 需要恢复连接（#{detail}）。已暂停自动同步；模型与建筑保留。")
          # Do not invoke connect/sync callbacks while faulted.
          return
        end
        job = data['scene_job']
        wait_decision = settle_cancel_wait!(
          job: job,
          session_id: @session,
          scene_upload: data['scene_upload'].is_a?(Hash) ? data['scene_upload'] : nil
        ) if @awaiting_cancel_exit
        if job && job['session_id'] == @session
          if job['state'] == 'computing'
            waiting = wait_decision && wait_decision[:outcome] == :still_computing
            if waiting || @user_cancelled_request_id == job['request_id']
              report('正在取消后台计算…') unless @status.to_s.include?('正在取消')
            elsif (@cleared_stale_job_ids || {})[job['request_id']]
              # S-8: do not revive a job the user already timed out.
              nil
            else
              @processing_job = job['request_id']
              @processing_job_since ||= Time.now
              @busy_escape_at ||= Time.now + 60
              report('正在后台计算体素，可继续建模；完成后逐批生成。')
            end
          elsif @processing_job == job['request_id']
            @processing_job = nil
            @processing_job_since = nil
            @busy_escape_at = nil
            if job['state'] == 'failed'
              if @user_cancelled_request_id == job['request_id'] ||
                  SceneUploadRecovery.user_cancelled_error?(job['error'])
                @user_cancelled_request_id = nil
                report('已取消当前同步；世界中已有方块保留。可再次点同步重来。')
              else
                pause_auto!(:compute_failed)
                @mesh_hashes = {}; @color_hashes = {}; @instance_hashes = {}; @replace = true
                clear_sync_stage
                report("模型计算失败 · 可以重试：#{job['error']}")
              end
            else
              report("计算完成：#{data['target_blocks']} 方块，正在逐批生成。")
              enter_sync_stage('place')
              maybe_report_height_clip(data)
            end
          end
        elsif @processing_job
          @processing_job = nil
          @processing_job_since = nil
        end
        # Auto-sync / quiet polls: non-modal clip notice once per revision.
        maybe_report_height_clip(data) if data['ready'] && !data['computing']
        if @tracking_import
          if job && job['state'] == 'failed'
            @tracking_import = false
            clear_sync_stage
            unless @user_cancelled_request_id == (job && job['request_id']) ||
                SceneUploadRecovery.user_cancelled_error?(job['error'])
              set_progress('计算失败，请查看上方提示')
            end
          elsif data['computing']
            # R9-03: do not treat HTTP status polls as compute progress (keeps stall watchdog honest).
            enter_sync_stage('compute')
            elapsed = @sync_stage_started_at ? (Time.now - @sync_stage_started_at).to_i : 0
            set_progress(SceneUploadRecovery.compute_elapsed_progress_text(elapsed_seconds: elapsed))
          elsif data['ready']
            total = data['target_blocks'].to_i
            remaining = data['pending'].to_i
            if remaining.zero?
              orphans = data['orphan_blocks'].to_i
              clipped = data['clipped_out_of_world'].to_i
              done = "处理完成：跳过 #{data['skipped']}，失败 #{data['conflicts']}"
              # R7-02: pending=0 is dispatch-done; retained orphans stay in the world on purpose.
              done += "；世界保留旧方块 #{orphans}（可用游戏内撤销清除）" if orphans.positive?
              done += "；已裁剪超高 #{clipped}" if clipped.positive?
              set_progress(done, 1, 1)
              clear_sync_stage
            else
              enter_sync_stage('place')
              note_sync_progress("place:#{remaining}")
              set_progress("Minecraft 处理中 #{total - remaining} / #{total}", total.zero? ? 1 : total - remaining, [total, 1].max)
            end
            @tracking_import = false if remaining.zero?
          end
        end
        status_line = if !@minecraft_online
          "服务已连接 · 游戏暂无响应（可能暂停或卡顿）· 模型参考点 #{binding['anchor'].join(', ')}"
        elsif @processing_job || data['computing']
          nil # job branch already reported
        elsif @scene_ready
          "游戏在线 · 可以同步 · 模型参考点 #{binding['anchor'].join(', ')}"
        else
          "已连接 · 可以同步 · 模型参考点 #{binding['anchor'].join(', ')}"
        end
        if status_line && !(quiet && was_connected && !previous_fault && @session == previous_session && @minecraft_online == previous_online)
          report_unless_sticky(status_line)
        elsif quiet
          refresh
        end
        after.call if after
    end

    # Shared terminal cleanup (E30-D-R06/R11).
    # :commit_success = Upload Accepted (keep construction tracking set by caller).
    # :idempotent_complete = Scene Complete; :clear_pending = Upload Abandoned.
    def finalize_upload_terminal!(mode:, revision: nil, hashes: nil)
      accepted = mode == :commit_success || mode == :idempotent_complete
      if accepted
        gen = @pending_generation.to_i
        gen = @generation.to_i if gen <= 0
        @accepted_generation = gen
      end
      @upload_id = nil
      @upload_text = nil
      @upload_index = 0
      @pending = nil
      @pending_document_token = nil
      @pending_mode = nil
      @pending_generation = 0
      apply_recovery_budget_reset!
      if mode == :commit_success && hashes.is_a?(Array) && hashes.length >= 3
        @mesh_hashes = hashes[0]
        @instance_hashes = hashes[1]
        @color_hashes = hashes[2]
        @settings_fingerprint = settings_sync_fingerprint
        @replace = false
        @revision = revision unless revision.nil?
        clear_pending_retry_budget!
      elsif mode == :idempotent_complete
        # PERF-04: keep hash baselines so a repeated sync can no-op instead of full replace.
        @settings_fingerprint = settings_sync_fingerprint
        @replace = false
        @revision = revision unless revision.nil?
        clear_pending_retry_budget!
      else
        # Recovery complete / abandoned — clear upload temps and stale sync UI.
        @mesh_hashes = {}
        @instance_hashes = {}
        @color_hashes = {}
        @settings_fingerprint = nil
        @replace = true
        @revision = revision unless revision.nil?
        @processing_job = nil
        @processing_job_since = nil
        @tracking_import = false
        @progress = nil
        clear_sync_stage
      end
      @dirty = true if !accepted && @generation.to_i != @accepted_generation.to_i
    end

    def apply_pending_recovery_decision!(decision)
      return if decision.nil?
      notice = SceneUploadRecovery.storage_recovered_notice(reason: decision[:reason])
      sticky = SceneUploadRecovery::STORAGE_RECOVERED_STICKY_SECONDS
      # D5-R10: update admission mode before acting (requery blocks send_pending).
      @pending_mode = DocumentLifecycle.pending_mode_from_decision(
        decision[:action],
        pause_reasons: auto_pause_reasons
      )
      case decision[:action]
      when :resume_pending
        # E30-D-R10: keep Pending; do not re-enable Auto Sync or start a timer.
        if auto_pause_reasons.include?(:storage_resume_required)
          report(
            SceneUploadRecovery.resume_pending_notice(reason: decision[:reason]),
            sticky_seconds: sticky
          )
        end
      when :wait_computing
        @processing_job = (@pending && @pending[0].is_a?(Hash)) ? @pending[0]['request_id'] : @processing_job
        @processing_job_since ||= Time.now
        @busy_escape_at ||= Time.now + 60
        enter_sync_stage('compute') unless @sync_stage == 'compute'
      when :align_upload_index
        # Same staging identity only — align next_index without reminting request_id.
        align = decision[:align_index]
        @upload_index = Integer(align) unless align.nil?
        report("已对齐核心分段进度（#{@upload_index}）。", sticky_seconds: sticky)
      when :hold_storage_fault, :requery
        # Keep pending identity; do not burn recovery budget / remint.
        nil
      when :idempotent_complete
        finalize_upload_terminal!(mode: :idempotent_complete)
        report('存储已恢复；先前请求已完成，无需重传。', sticky_seconds: sticky)
      when :restart_from_zero
        # Staging lost/expired: never blind-continue mid-upload index.
        @upload_index = 0
        handle_scene_restart_from_zero(
          'SCENE_UPLOAD_EXPIRED',
          "staging recovery (#{decision[:reason]})"
        )
        report(notice, sticky_seconds: sticky)
      when :cancel_then_remint
        @upload_index = 0
        handle_scene_staging_corrupt("staging recovery (#{decision[:reason]})")
        report(notice, sticky_seconds: sticky)
      when :clear_and_reexport, :clear_pending
        finalize_upload_terminal!(mode: :clear_pending)
        report(notice, sticky_seconds: sticky)
      else
        unless decision[:safe]
          finalize_upload_terminal!(mode: :clear_pending)
          report(notice, sticky_seconds: sticky)
        end
      end
    end

    def maybe_report_height_clip(data)
      clipped = data['clipped_out_of_world'].to_i
      return if clipped <= 0
      rev = data['revision']
      return if rev == @last_clip_report_revision
      text = SceneUploadRecovery.clipped_status_text(
        clipped: clipped,
        build_min_y: data['build_min_y'],
        build_max_y: data['build_max_y']
      )
      return unless text
      @last_clip_report_revision = rev
      report(text)
    end

    def select_roots
      return report('正在处理，请稍候。') if @busy || @exporting || @handoff_in_progress
      return report('当前有待继续的上传事务，请等待完成或先点击「取消并重来」后再切换所选对象。') if @pending
      model = Sketchup.active_model
      return report('请退出组/组件编辑后再同步所选对象。') unless model.active_path.nil?
      roots = model.selection.select { |e| e.is_a?(Sketchup::Group) || e.is_a?(Sketchup::ComponentInstance) }
      selected_faces = model.selection.grep(Sketchup::Face)
      return report('请先选择至少一个组、组件或面。') if roots.empty? && selected_faces.empty?
      # Preserve manual job across rebind reset (D4-R18).
      saved_job = @sync_job
      # D5-R15: do not inherit new roots/scope/hashes while handoff/bind is pending.
      return unless switch_or_rebind_document!(model, reason: :roots)
      if saved_job && %i[manual_full manual_selection].include?(saved_job[:intent] || saved_job['intent'])
        @sync_job = SyncJob.begin_job(
          saved_job[:intent] || saved_job['intent'],
          generation: @generation,
          document_token: @document_token,
          job_id: saved_job[:job_id] || saved_job['job_id']
        )
      end
      @roots = roots; @selected_faces = selected_faces; @scope = 'selection'
      # The global model origin is fixed; never re-center on the selected bounds.
      @origin = [0.0, 0.0, 0.0]
      # PERF-04: keep mesh/instance/color hash baselines so a repeated selection sync
      # can no-op or send a true incremental diff instead of another full replace.
      changed
      job = @sync_job
      connect { sync_now(job: job) }
    end

    def sync_now(job: nil)
      # R9-02: do not start a new scene while a cancelled compute is still exiting.
      return report('正在取消后台计算，请稍候。') if cancel_blocking?
      return if sync_blocked_by_storage?
      return report('后台正在计算模型，请稍候。') if @processing_job
      if @busy || @exporting
        clear_sync_job if job && job[:intent] != :automatic
        return report('正在处理，请稍候。')
      end
      job = SyncJob.resolve_job(
        @sync_job, job,
        document_token: @document_token,
        generation: @generation
      )
      @sync_job = job
      bind_model(Sketchup.active_model) unless @model
      unless @model.equal?(Sketchup.active_model) &&
             DocumentLifecycle.same_document?(@document_token, Sketchup.active_model)
        clear_sync_job
        return report('同步暂停：请切回已绑定的 SketchUp 文档。')
      end
      return connect { sync_now(job: job) unless @storage_fault } unless @session
      if @pending
        # An older queued payload must not consume a fresh manual clear_revoked grant.
        clear_sync_job
        # D4-R08: document pause must not permanently block resume of kept pending.
        @document_paused = false if @model.equal?(Sketchup.active_model)
        return send_pending
      end
      @exporting = true
      @sync_abort = false
      @document_paused = false
      @dirty = false
      generation = @generation
      export_document_token = @document_token
      active_path = (@model.active_path || []).map(&:persistent_id)
      @export_model = @model
      @edit_inverse = @model.edit_transform.inverse
      watch_geometry
      enter_sync_stage('export')
      set_progress('正在提取模型')
      report('正在提取模型…')
      # Keep hashing + JSON.generate inside the Fiber. Doing them on the timer
      # callback after Fiber ends freezes SketchUp (and can crash) on large models.
      fiber = Fiber.new do
        @export_fiber_active = true
        begin
          meshes = {}; instances = {}
          @face_count = 0
          @export_hashes = {}
          @used_cache_keys = {}
          @export_metrics = { built: 0, reused: 0 }
          if @scope == 'model'
            collect_definition(@model, IDENTITY, ['model'], meshes, instances)
          else
            @roots.each { |root| collect(root, IDENTITY, [], meshes, instances) if root.valid? }
            collect_selected_faces(@selected_faces, meshes, instances) if @selected_faces && !@selected_faces.empty?
          end
          raise '已取消导出' if @sync_abort
          { stage: :collected, meshes: meshes, instances: instances }
        ensure
          @export_fiber_active = false
        end
      end
      @export_timer = start_timer!(0.01, true) do
        begin
          if @sync_abort
            stop_timer_id!(@export_timer) if @export_timer
            @export_timer = nil
            @exporting = false
            @export_fiber_active = false
            clear_sync_stage
            next
          end
          if generation != @generation || !@model.equal?(Sketchup.active_model) ||
             !DocumentLifecycle.same_document?(export_document_token, Sketchup.active_model) ||
             active_path != (@model.active_path || []).map(&:persistent_id)
            stop_timer_id!(@export_timer) if @export_timer
            @export_timer = nil
            @exporting = false
            @export_fiber_active = false
            @dirty = true
            @export_abort_streak = (@export_abort_streak || 0) + 1
            @sync_quiet_s = DocumentLifecycle.sync_quiet_seconds(abort_streak: @export_abort_streak)
            clear_sync_stage
            clear_sync_job
            report('模型已变化，等待下一次同步。')
            next
          end
          @slice_deadline = monotonic + 0.004
          result = fiber.resume
          note_sync_progress("export:#{@face_count.to_i}")
          next if fiber.alive?
          stop_timer_id!(@export_timer) if @export_timer
          @export_timer = nil
          next if @sync_abort
          @export_abort_streak = 0
          @sync_quiet_s = 0.35
          @mesh_cache.delete_if { |cache_key, _| !@used_cache_keys.key?(cache_key) }
          meshes = result[:meshes]
          instances = result[:instances]
          # D9R-01 / R10-03 / R10-04: deleted/hidden roots or all-hidden faces must not
          # silently upload an empty scene, nor spin-retry auto sync without backoff.
          if @scope == 'selection'
            total_roots = Array(@roots).length
            @roots = Array(@roots).select { |root| root && root.respond_to?(:valid?) && root.valid? }
            @selected_faces = Array(@selected_faces).select { |face| face && face.respond_to?(:valid?) && face.valid? }
            dropped_roots = total_roots - @roots.length
            if (@roots.empty? && @selected_faces.empty?) || instances.empty?
              @exporting = false
              @dirty = false
              @retry_at = Time.now + 5
              @skip_roots_note = nil
              clear_sync_stage
              clear_sync_job
              # D9R-01: sticky so a later success/status line does not instantly wipe the cancel reason.
              report('所选对象已删除或不可见，已取消同步（未提交空场景）。', sticky_seconds: 8)
              next
            end
            # R11-03: do not sticky-then-plain-report; carry note into first upload status.
            @skip_roots_note = if dropped_roots > 0
              "已跳过 #{dropped_roots} 个已删除对象，继续同步剩余 #{@roots.length + @selected_faces.length} 个所选对象"
            end
          elsif instances.empty?
            @exporting = false
            @dirty = false
            @retry_at = Time.now + 5
            @skip_roots_note = nil
            clear_sync_stage
            clear_sync_job
            report('当前模型无可同步几何，已取消同步（未提交空场景）。', sticky_seconds: 8)
            next
          end
          # Continue cooperative packing on a second Fiber so SketchUp keeps painting.
          start_payload_fiber!(meshes, instances, job)
        rescue StandardError => e
          stop_timer_id!(@export_timer) if @export_timer
          @export_timer = nil
          @exporting = false
          @export_fiber_active = false
          @dirty = true
          @skip_roots_note = nil
          pause_auto!(:export_failed)
          clear_sync_stage
          clear_sync_job
          report("导出失败: #{e.message}")
        end
      end
    end

    def start_payload_fiber!(meshes, instances, job)
      set_progress('正在打包模型…')
      report('正在打包模型（大模型会分片进行，请勿强制结束 SketchUp）…')
      fiber = Fiber.new do
        @export_fiber_active = true
        begin
          prepare_payload(meshes, instances, job)
          :uploaded
        ensure
          @export_fiber_active = false
        end
      end
      @export_timer = start_timer!(0.01, true) do
        begin
          if @sync_abort
            stop_timer_id!(@export_timer) if @export_timer
            @export_timer = nil
            @exporting = false
            @export_fiber_active = false
            clear_sync_stage
            next
          end
          @slice_deadline = monotonic + 0.004
          fiber.resume
          note_sync_progress("pack:#{@face_count.to_i}")
          next if fiber.alive?
          stop_timer_id!(@export_timer) if @export_timer
          @export_timer = nil
          @exporting = false
        rescue StandardError => e
          stop_timer_id!(@export_timer) if @export_timer
          @export_timer = nil
          @exporting = false
          @export_fiber_active = false
          @dirty = true
          pause_auto!(:export_failed)
          clear_sync_stage
          clear_sync_job
          report("打包失败: #{e.message}")
        end
      end
    end

    def monotonic
      Process.clock_gettime(Process::CLOCK_MONOTONIC)
    end

    def yield_export
      return unless @export_fiber_active
      @slice_deadline ||= monotonic + 0.004
      return if monotonic < @slice_deadline
      Fiber.yield
      @slice_deadline = monotonic + 0.004
    end

    def layer_visible?(layer)
      return false unless layer.visible?
      folder = layer.folder
      while folder
        return false unless folder.visible?
        folder = folder.folder
      end
      true
    end

    def recolor_cached(cached)
      return cached if cached[:material_epoch] == (@material_epoch || 0)
      colors = cached[:materials].each_with_index.map do |material, index|
        yield_export if (index % 256).zero?
        material && material.valid? ? material_paint(material) : nil
      end
      return { **cached, material_epoch: @material_epoch || 0 } if colors == cached[:mesh]['colors']
      { **cached, mesh: { **cached[:mesh], 'colors' => colors }, material_epoch: @material_epoch || 0,
        color_hash: Digest::SHA256.hexdigest(JSON.generate(colors)) }
    end

    def collect_selected_faces(faces, meshes, instances)
      valid_faces = Array(faces).select do |face|
        face && face.respond_to?(:valid?) && face.valid? && !face.hidden? && layer_visible?(face.layer)
      end.sort_by(&:persistent_id)
      return if valid_faces.empty?
      vertices = []; triangles = []; colors = []
      valid_faces.each do |face|
        mesh = face.mesh(0)
        offset = vertices.length
        mesh.points.each_with_index do |point, index|
          vertices << [point.x * METERS, point.y * METERS, point.z * METERS]
          yield_export if (index % 256).zero?
        end
        material = face.material || face.back_material
        paint = material_paint(material)
        mesh.polygons.each_with_index do |polygon, index|
          raise '遇到非三角网格' unless polygon.length == 3
          triangles << polygon.map { |vi| offset + vi.abs - 1 }
          colors << paint
          yield_export if (index % 256).zero?
        end
        @face_count += 1
        yield_export
      end
      return if triangles.empty?
      key = 'selected-faces'
      meshes[key] = { 'vertices' => vertices, 'triangles' => triangles, 'colors' => colors }
      instances[key] = {
        'mesh_id' => key,
        'transform' => [1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0],
        'color' => nil
      }
    end

    def collect(entity, parent_transform, path, meshes, instances, adjustment = IDENTITY, inherited = nil)
      return if entity.hidden? || !layer_visible?(entity.layer)
      definition = entity.definition
      transform = parent_transform * adjustment * entity.transformation
      path = path + [entity.persistent_id.to_s]
      collect_definition(definition, transform, path, meshes, instances, material_paint(entity.material) || inherited)
    end

    def collect_definition(definition, transform, path, meshes, instances, inherited = nil)
      key = definition.is_a?(Sketchup::Model) ? 'model-geometry' : "definition-#{definition.persistent_id}"
      adjustment = @export_model && definition.entities == @export_model.active_entities ? @edit_inverse : IDENTITY
      # SketchUp bakes the edit transform into the active definition and makes
      # the open-path instance transforms identity. Restore the mesh frame and
      # its instance transform together, including other shared instances.
      transform = transform * adjustment.inverse
      @mesh_cache ||= {}; @export_hashes ||= {}; @used_cache_keys ||= {}
      @export_metrics ||= { built: 0, reused: 0 }
      @used_cache_keys[key] = true
      force_full = !!@force_full_mesh
      # D4-R19: reuse by key presence (local deletes do not bump global epoch).
      if !force_full && !meshes.key?(key) && (cached = @mesh_cache[key])
        if cached[:color_source] != COLOR_SOURCE_VERSION
          cached = recolor_cached(cached.merge(material_epoch: -1, color_source: COLOR_SOURCE_VERSION))
        else
          cached = recolor_cached(cached)
        end
        @mesh_cache[key] = cached
        meshes[key] = cached[:mesh]
        @export_hashes[key] = cached
        @face_count += cached[:faces]
        @export_metrics[:reused] += 1
      end
      unless meshes.key?(key)
        faces_before = @face_count
        vertices = []; triangles = []; colors = []; materials = []
        # Avoid entities.grep(...).sort_by on huge definitions — that alone freezes SketchUp.
        faces = []
        definition.entities.each_with_index do |entity, index|
          yield_export if (index % 256).zero?
          faces << entity if entity.is_a?(Sketchup::Face)
        end
        faces.sort_by!(&:persistent_id)
        yield_export
        faces.each do |face|
          next if face.hidden? || !layer_visible?(face.layer)
          mesh = face.mesh(0)
          offset = vertices.length
          mesh.points.each_with_index do |point, index|
            p = point.transform(adjustment)
            vertices << [p.x*METERS, p.y*METERS, p.z*METERS]
            yield_export if (index % 256).zero?
          end
          material = face.material || face.back_material
          paint = material_paint(material)
          mesh.polygons.each_with_index do |polygon, index|
            raise '遇到非三角网格' unless polygon.length == 3
            triangles << polygon.map { |vi| offset + vi.abs - 1 }
            materials << material
            colors << paint
            yield_export if (index % 256).zero?
          end
          @face_count += 1
          yield_export
        end
        meshes[key] = { 'vertices' => vertices, 'triangles' => triangles, 'colors' => colors }
        yield_export
        geometry_hash = Digest::SHA256.hexdigest(JSON.generate({ 'vertices' => vertices, 'triangles' => triangles }))
        yield_export
        color_hash = Digest::SHA256.hexdigest(JSON.generate(colors))
        yield_export
        cached = { mesh: meshes[key], materials: materials, material_epoch: @material_epoch || 0, faces: @face_count - faces_before,
                   color_source: COLOR_SOURCE_VERSION,
                   geometry_hash: geometry_hash,
                   color_hash: color_hash }
        @mesh_cache[key] = cached unless force_full
        @export_hashes[key] = cached
        @export_metrics[:built] += 1
      end
      unless meshes[key]['triangles'].empty?
        raw = transform.to_a
        matrix = (0...4).flat_map { |r| (0...4).map { |c| raw[c*4+r] } }
        [3, 7, 11].each { |i| matrix[i] *= METERS }
        instances[path.join('/')] = { 'mesh_id' => key, 'transform' => matrix, 'color' => inherited }
      end
      definition.entities.each do |child|
        collect(child, transform, path, meshes, instances, adjustment, inherited) if child.is_a?(Sketchup::Group) || child.is_a?(Sketchup::ComponentInstance)
      end
      yield_export
    end

    def load_stable_swatches
      @stable_swatches = {}
      @stable_block_ids = {}
      return unless File.file?(SWATCHES_PATH)
      data = JSON.parse(File.read(SWATCHES_PATH, encoding: 'UTF-8'))
      blocks = data['blocks']
      return unless blocks.is_a?(Hash)
      @stable_swatches = data
      @stable_block_ids = blocks.keys.each_with_object({}) { |id, map| map[id] = true }
    rescue StandardError
      @stable_swatches = {}
      @stable_block_ids = {}
    end

    def materials_library_root
      path = Sketchup.find_support_file('Materials')
      return path if path && !path.empty? && File.directory?(path)
      major = Sketchup.version.to_i
      candidates = [
        File.join(ENV.fetch('APPDATA', ''), 'SketchUp', "SketchUp #{major}", 'SketchUp', 'Materials'),
        File.join(ENV.fetch('APPDATA', ''), 'SketchUp', "SketchUp 20#{major}", 'SketchUp', 'Materials')
      ]
      candidates.find { |candidate| File.directory?(candidate) }
    end

    def install_stable_materials
      @materials_library_status = nil
      blocks = (@stable_swatches || {})['blocks']
      unless blocks.is_a?(Hash) && !blocks.empty?
        @materials_library_status = '未找到 stable 色板数据。'
        return
      end
      root = materials_library_root
      unless root
        @materials_library_status = '无法定位 SketchUp Materials 目录，跳过色板安装。'
        return
      end
      target = File.join(root, 'SU2MC', 'Stable')
      # D4-R06: library stamp follows palette version, not plugin patch VERSION.
      stamp = DocumentLifecycle.materials_library_stamp(@stable_swatches['palette_version'], blocks.size)
      marker = File.join(target, '.su2mc-version')
      if File.file?(marker) && File.read(marker, encoding: 'UTF-8').to_s.strip == stamp
        @materials_library_status = "材质库已就绪：SU2MC / Stable（#{blocks.size}）"
        return
      end
      FileUtils.mkdir_p(target)
      model = Sketchup.active_model
      return (@materials_library_status = '无活动模型，稍后再装色板。') unless model
      materials = model.materials
      existing_names = blocks.keys.select { |block| materials[block] }
      plan = DocumentLifecycle.material_install_plan(existing_names, blocks.keys)
      created = []
      begin
        plan[:create].each do |block|
          rgb = blocks[block]
          material = materials.add(block)
          created << material
          next unless material && (material.name == block || material.display_name == block)
          material.color = Sketchup::Color.new(rgb[0], rgb[1], rgb[2])
          material.save_as(File.join(target, "#{block.sub(/\Aminecraft:/, '')}.skm"))
        end
        # Existing same-named materials are skipped — never overwrite color/texture/alpha.
        File.write(marker, stamp, encoding: 'UTF-8')
        skipped = plan[:skip].size
        @materials_library_status = "已安装材质库到 SU2MC / Stable（新建 #{plan[:create].size}，保留用户材质 #{skipped}）"
      ensure
        created.each do |material|
          begin
            materials.remove(material) if material.valid?
          rescue StandardError
          end
        end
      end
    rescue StandardError => error
      @materials_library_status = "材质库安装失败：#{error.message}"
    end

    def material_block(material)
      return nil unless material && @stable_block_ids && !@stable_block_ids.empty?
      [material.name, material.display_name].each do |name|
        return name if name && @stable_block_ids[name]
      end
      nil
    end

    def material_paint(material)
      return nil unless material
      epoch = @material_epoch || 0
      if @material_paint_cache_epoch != epoch || !@material_paint_cache
        @material_paint_cache = {}
        @material_paint_cache_epoch = epoch
      end
      oid = material.object_id
      return @material_paint_cache[oid] if @material_paint_cache.key?(oid)
      block = material_block(material)
      result = block || material_rgb(material)
      @material_paint_cache[oid] = result
      result
    end

    # Prefer the texture's average colour. SketchUp Material#color is often white
    # for un-colorized textures, which made every painted face map to one block.
    def material_rgb(material)
      return nil unless material
      color = textured_material_color(material) || material.color
      return nil unless color
      alpha = begin
        raw_alpha = material.respond_to?(:alpha) ? material.alpha : 1.0
        ((raw_alpha.nil? ? 1.0 : raw_alpha.to_f) * 255.0).round.clamp(0, 255)
      rescue StandardError
        255
      end
      [color.red.to_i.clamp(0, 255), color.green.to_i.clamp(0, 255), color.blue.to_i.clamp(0, 255), alpha]
    end

    def textured_material_color(material)
      texture = material.texture
      return nil unless texture
      colorized = begin
        material.materialType == Sketchup::Material::MATERIAL_COLORIZED_TEXTURED
      rescue StandardError
        false
      end
      if colorized
        begin
          # image_rep(true) already includes tint/shift; average that bitmap.
          rep = texture.image_rep(true)
          avg = average_image_rep_color(rep)
          return avg if avg
        rescue StandardError
          # Fall through to Texture#average_color / Material#color.
        end
      end
      begin
        texture.average_color
      rescue StandardError
        nil
      end
    end

    def average_image_rep_color(rep)
      return nil unless rep
      # Prefer a coarse UV grid over ImageRep#colors to keep large textures cheap.
      samples = []
      steps = 8
      uv_errors = 0
      steps.times do |y|
        steps.times do |x|
          color = begin
            rep.color_at_uv((x + 0.5) / steps, (y + 0.5) / steps, true)
          rescue StandardError
            uv_errors += 1
            nil
          end
          next unless color && color.alpha.to_i > 16
          samples << color
        end
      end
      warn("[SU2MC] texture UV sampling skipped #{uv_errors} point(s)") if uv_errors > 0 && samples.empty?
      return nil if samples.empty?
      weight = samples.sum { |c| c.alpha.to_f }
      return nil if weight <= 0
      Sketchup::Color.new(
        (samples.sum { |c| c.red.to_f * c.alpha } / weight).round,
        (samples.sum { |c| c.green.to_f * c.alpha } / weight).round,
        (samples.sum { |c| c.blue.to_f * c.alpha } / weight).round
      )
    end

    def cached_hash(key, mesh, field)
      cached = (@export_hashes || {})[key]
      cached && cached[:mesh].equal?(mesh) ? cached[field] : yield
    end

    def prepare_payload(meshes, instances, job = @sync_job)
      mesh_hashes = {}
      meshes.each_with_index do |(k, v), index|
        yield_export if (index % 8).zero?
        mesh_hashes[k] = cached_hash(k, v, :geometry_hash) {
          Digest::SHA256.hexdigest(JSON.generate(v.reject { |field, _| field == 'colors' }))
        }
      end
      yield_export
      color_hashes = {}
      meshes.each_with_index do |(k, v), index|
        yield_export if (index % 8).zero?
        color_hashes[k] = cached_hash(k, v, :color_hash) {
          Digest::SHA256.hexdigest(JSON.generate(v['colors']))
        }
      end
      yield_export
      instance_hashes = {}
      instances.each_with_index do |(k, v), index|
        yield_export if (index % 32).zero?
        instance_hashes[k] = Digest::SHA256.hexdigest(JSON.generate(v))
      end
      yield_export
      replace = !!@replace
      # Authorization is bound to this job only; failures clear the job so auto
      # sync cannot inherit a leftover manual clear_revoked grant.
      live_job_id = @sync_job && (@sync_job[:job_id] || @sync_job['job_id'])
      clear_revoked = SyncJob.prepare_clear_revoked?(
        job,
        document_token: @document_token,
        job_id: job && (job[:job_id] || job['job_id']),
        current_job_id: live_job_id
      )
      clear_sync_job
      # D4-R30: pending generation at payload create; accepted only after Core accept.
      @pending_generation = @generation
      # PERF-04 / R-2: geometry + settings must both match before no-op.
      settings_unchanged = settings_sync_fingerprint == @settings_fingerprint
      # Settings drift (scale/block/mode/palette/exclude) needs a full replace rebuild.
      replace = true if !settings_unchanged && !@settings_fingerprint.nil?
      baselines_match = mesh_hashes == @mesh_hashes &&
                        color_hashes == @color_hashes &&
                        instance_hashes == @instance_hashes &&
                        settings_unchanged
      if baselines_match && !clear_revoked
        @replace = false
        @dirty = false
        clear_sync_stage
        set_progress(nil)
        report('模型无变化，已跳过同步。')
        return
      end
      changed_meshes, changed_colors, changed_instances, deleted = Incremental.changes(
        meshes, instances, mesh_hashes, color_hashes, instance_hashes,
        @mesh_hashes, @color_hashes, @instance_hashes, replace: replace
      )
      yield_export
      if !replace && changed_meshes.empty? && changed_colors.empty? &&
          changed_instances.empty? && deleted.empty? && !clear_revoked && settings_unchanged
        @dirty = false
        clear_sync_stage
        set_progress(nil)
        report('模型无变化，已跳过同步。')
        return
      end
      # E27-R09: new independent Scene export gets a fresh recovery budget.
      # Remint of an existing pending must never call this path.
      apply_recovery_budget_reset!
      payload = { 'session_id' => @session, 'request_id' => SecureRandom.uuid,
                  'base_revision' => @revision, 'replace' => replace,
                  'clear_revoked' => !!clear_revoked,
                  'scale' => @scale, 'block' => @block, 'origin' => @origin,
                  'mode' => @mode || 'single', 'palette' => palette_families(@palette),
                  'exclude' => exclude_flags,
                  'meshes' => changed_meshes, 'mesh_colors' => changed_colors,
                  'instances' => changed_instances, 'deleted' => deleted,
                  'document_token' => @document_token }
      @pending_document_token = @document_token
      # D15-01: fresh authorized payload is ready to send (nil would fail-closed).
      @pending_mode = :ready_to_resume
      @pending = [payload, mesh_hashes, instance_hashes, color_hashes]
      @cleared_stale_job_ids = {}
      clear_pending_retry_budget!
      # R-4: counts only — never re-serialize large meshes just for a status crumb.
      begin
        Sketchup.set_status_text(
          "SU2MC: 打包 replace=#{replace} meshes=#{changed_meshes.length} " \
          "instances=#{changed_instances.length} deleted=#{deleted.length}"
        )
      rescue StandardError
      end
      yield_export
      send_pending
    end

    def apply_recovery_budget_reset!
      reset = SceneUploadRecovery.reset_cycles
      @scene_corrupt_cycles = reset[:corrupt]
      @scene_write_fail_cycles = reset[:write_fail]
      @scene_restart_cycles = reset[:restart]
    end

    # R7-03 / R8-04 / R8-07: expired / restarted / incomplete / out-of-order —
    # keep session+pending; budgeted remint; never blanket-clear.
    def handle_scene_restart_from_zero(code, labeled)
      decision = SceneUploadRecovery.on_restart_from_zero(
        code: code, cycles: @scene_restart_cycles
      )
      @scene_restart_cycles = decision[:cycles]
      return report("场景需从第零段重传但无待上传数据 (#{labeled})") unless @pending && @pending[0]
      if decision[:action] == :pause
        pause_auto!(:recovery_budget_exhausted) if decision[:pause_auto]
        @dirty = true
        @retry_at = Time.now + decision[:retry_seconds]
        report("场景从零重传已达恢复上限 (#{labeled})。数据已保留；点击立即同步可重新开放预算。")
        return
      end
      if decision[:remint]
        SceneUploadRecovery.remint_request_id!(@pending[0], new_id: SecureRandom.uuid)
        @upload_id = nil
        @upload_text = nil
      end
      @upload_index = 0
      # D15-01: remint keeps pending — authorize send (nil would fail-closed).
      @pending_mode = :ready_to_resume unless decision[:pause_auto]
      @dirty = true
      @retry_at = Time.now + decision[:retry_seconds]
      if decision[:pause_auto]
        pause_auto!(:recovery_budget_exhausted)
        report("场景上传需从第零段重传 (#{labeled})；已保留待同步数据（#{@scene_restart_cycles}/#{SceneUploadRecovery::MAX_CYCLES}）。自动同步已暂停；点击立即同步可继续。")
      else
        report("场景上传需从第零段重传 (#{labeled})；已保留待同步数据（#{@scene_restart_cycles}/#{SceneUploadRecovery::MAX_CYCLES}）。")
        delay = decision[:retry_seconds]
        schedule_continuation(delay) {
          send_pending if @pending && pending_continuation_ok? && Time.now >= (@retry_at || Time.at(0))
        }
      end
    end

    def handle_scene_write_failed(labeled)
      decision = SceneUploadRecovery.on_write_failed(cycles: @scene_write_fail_cycles)
      @scene_write_fail_cycles = decision[:cycles]
      @dirty = true
      @retry_at = Time.now + decision[:retry_seconds]
      # Keep @session / @pending / @upload_index for same-segment retry.
      if decision[:pause_auto]
        pause_auto!(:recovery_budget_exhausted)
        report("场景写入失败已达恢复上限 (#{labeled})。数据已保留；点击立即同步可重新开放预算。")
      else
        @pending_mode = :ready_to_resume
        report("场景写入失败 (#{labeled})；保留分段并稍后重试（#{@scene_write_fail_cycles}/#{SceneUploadRecovery::MAX_CYCLES}）。")
        delay = decision[:retry_seconds]
        schedule_continuation(delay) {
          send_pending if @pending && pending_continuation_ok? && Time.now >= (@retry_at || Time.at(0))
        }
      end
    end

    def handle_scene_staging_corrupt(labeled)
      decision = SceneUploadRecovery.on_staging_corrupt(cycles: @scene_corrupt_cycles)
      @scene_corrupt_cycles = decision[:cycles]
      @dirty = true
      @retry_at = Time.now + decision[:retry_seconds]
      if decision[:action] == :pause || !decision[:cancel]
        pause_auto!(:recovery_budget_exhausted) if decision[:pause_auto]
        report("场景暂存损坏恢复已暂停 (#{labeled})。数据已保留；点击立即同步可重新开放预算。")
        return
      end
      recover_corrupt_staging(labeled, decision)
    end

    # E27-R06/R09: cancel corrupt staging, remint request_id, restart from segment zero.
    def recover_corrupt_staging(labeled, decision)
      return report("场景暂存损坏但无待上传数据 (#{labeled})") unless @pending && @pending[0]
      old_id = @upload_id || @pending[0]['request_id']
      session = @session || @pending[0]['session_id']
      body = SceneUploadRecovery.cancel_body(session_id: session, request_id: old_id)
      report("场景暂存损坏；正在取消旧暂存并换新请求身份…")
      snap = capture_continuation_id
      request('/v1/scene/cancel', body, failure: proc { |error|
        next unless continuation_current?(snap)
        if SceneUploadRecovery.cancel_allows_remint_from_failure?(error)
          finish_corrupt_remint(labeled, decision)
        else
          @dirty = true
          @retry_at = Time.now + 5
          pause_auto!(:recovery_budget_exhausted) if decision[:pause_auto]
          report("取消损坏暂存失败: #{SceneUploadRecovery.failure_text(error)}。点击立即同步重试。")
        end
      }) do |_data|
        next unless continuation_current?(snap)
        finish_corrupt_remint(labeled, decision)
      end
    end

    def finish_corrupt_remint(labeled, decision)
      return unless @pending && @pending[0]
      SceneUploadRecovery.remint_request_id!(@pending[0], new_id: SecureRandom.uuid)
      @upload_id = nil
      @upload_text = nil
      @upload_index = 0
      @dirty = true
      @retry_at = Time.now + decision[:retry_seconds]
      if decision[:pause_auto]
        pause_auto!(:recovery_budget_exhausted)
        report("场景暂存已换新身份，但恢复预算已用尽 (#{labeled})。点击立即同步继续。")
      else
        @pending_mode = :ready_to_resume
        report("场景暂存已清理并换新请求；从第零段重传（#{@scene_corrupt_cycles}/#{SceneUploadRecovery::MAX_CYCLES}）。")
        schedule_continuation(0.05) { send_pending if @pending && pending_continuation_ok? }
      end
    end

    def send_pending
      return if @busy || @pending.nil? || @handoff_in_progress
      return report('正在取消后台计算，请稍候。') if cancel_blocking?
      return if sync_blocked_by_storage?
      unless pending_continuation_ok?
        if DocumentLifecycle.pending_manual_resume_blocking?(auto_pause_reasons)
          @progress = nil
          return report('上传已暂停：请点击立即同步以继续已授权事务。')
        end
        if @pending_mode == :wait_reconcile || @pending_mode == :wait_computing || @pending_mode.nil?
          @progress = nil
          @next_health = Time.at(0)
          report('正在向核心确认待上传状态，请稍候…')
          connect { send_pending if @pending && pending_continuation_ok? }
          return
        end
        @progress = nil
        return report('上传已暂停：请切回已绑定的 SketchUp 文档后继续。')
      end
      pending = @pending
      id_changed = @upload_id != pending[0]['request_id']
      if id_changed || @upload_text.nil?
        @upload_id = pending[0]['request_id']
        # Large scenes: JSON.generate can take many seconds and freeze SketchUp if done
        # on the main fiber without interruption. Build on a helper thread and yield.
        set_progress('正在序列化上传数据…') if @export_fiber_active
        payload_body = pending[0]
        if @export_fiber_active
          builder = Thread.new { JSON.generate(payload_body) }
          until builder.join(0.004)
            Fiber.yield
            raise '已取消导出' if @sync_abort
          end
          @upload_text = builder.value
        else
          @upload_text = JSON.generate(payload_body)
        end
        yield_export if @export_fiber_active
        @upload_index = 0 if id_changed || @upload_index.nil?
      end
      chunk_size = 256 * 1024
      parts = (@upload_text.length.to_f / chunk_size).ceil
      enter_sync_stage('upload')
      if @upload_index < parts
        note_sync_progress("upload:#{@upload_index}/#{parts}")
        set_progress("上传模型 #{@upload_index} / #{parts} 段", @upload_index, parts)
        upload_msg = "正在上传模型：第 #{@upload_index + 1} / #{parts} 段…"
        if @skip_roots_note && @upload_index.zero?
          upload_msg = "#{@skip_roots_note}。#{upload_msg}"
          @skip_roots_note = nil
          report(upload_msg, sticky_seconds: 6)
        else
          report_unless_sticky(upload_msg)
        end
        request('/v1/scene/part', { 'session_id' => @session, 'request_id' => @upload_id,
                'index' => @upload_index, 'text' => @upload_text[@upload_index * chunk_size, chunk_size] }) do |_data|
          next if @sync_abort || @document_paused || !@pending.equal?(pending) || @storage_fault || @handoff_in_progress
          next unless pending_continuation_ok?
          @upload_index += 1
          note_sync_progress("upload:#{@upload_index}/#{parts}")
          schedule_continuation(0.001) {
            send_pending if @pending.equal?(pending) && pending_continuation_ok?
          }
        end
        return
      end
      note_sync_progress("upload:commit/#{parts}")
      request('/v1/scene/commit', { 'session_id' => @session, 'request_id' => @upload_id, 'parts' => parts }) do |data|
        next if @sync_abort || @document_paused || !@pending.equal?(pending) || @storage_fault || @handoff_in_progress
        next unless pending_continuation_ok?
        # Keep connection semantics; do not clear storage_fault from commit alone.
        @core_connected = true
        @core_ready = !@storage_fault
        @minecraft_online = data.fetch('minecraft_online', true)
        @scene_ready = data.key?('ready') ? !!data['ready'] : @scene_ready
        @tracking_import = true
        enter_sync_stage('compute')
        set_progress('正在后台计算体素')
        @processing_job = @upload_id
        @processing_job_since = Time.now
        @busy_escape_at = Time.now + 60
        @color_matches = data['color_matches'] || []
        @palette_categories = data['palette_categories'] || []
        @candidate_count = data['candidate_count']
        finalize_upload_terminal!(
          mode: :commit_success,
          revision: data['revision'],
          hashes: [pending[1], pending[2], pending[3]]
        )
        # R12-02: keep skip-roots sticky visible through short commit round-trips.
        report_unless_sticky('模型上传完成，正在后台计算体素，可继续建模。')
      end
    end
  end

  unless file_loaded?(__FILE__)
    boot
    file_loaded(__FILE__)
  end
end

