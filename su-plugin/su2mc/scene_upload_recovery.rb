# frozen_string_literal: true

module SU2MC
  # Pure helpers for Scene part/commit recovery (E27-R06/R09). SketchUp UI calls these;
  # headless tests assert decisions and remint sequences without SketchUp::Http.
  module SceneUploadRecovery
    MAX_CYCLES = 3
    # Exact Core Conflict when cancel targets a gone staging/compute identity.
    CANCEL_GONE_DETAIL = 'No matching scene computation is running'

    module_function

    def budget_open?(cycles)
      Integer(cycles || 0) < MAX_CYCLES
    rescue ArgumentError, TypeError
      false
    end

    # WRITE_FAILED: keep identity + segment index; bump cycle; pause when exhausted.
    def on_write_failed(cycles:)
      next_cycles = Integer(cycles || 0) + 1
      {
        action: :retry_same_segment,
        cycles: next_cycles,
        pause_auto: next_cycles >= MAX_CYCLES,
        retry_seconds: 2,
        keep_pending: true,
        remint: false,
        cancel: false
      }
    end

    # STAGING_CORRUPT: must cancel then remint — never only reset upload_index.
    def on_staging_corrupt(cycles:)
      next_cycles = Integer(cycles || 0) + 1
      if next_cycles > MAX_CYCLES
        {
          action: :pause,
          cycles: next_cycles,
          pause_auto: true,
          retry_seconds: 5,
          keep_pending: true,
          remint: false,
          cancel: false
        }
      else
        {
          action: :cancel_then_remint,
          cycles: next_cycles,
          pause_auto: next_cycles >= MAX_CYCLES,
          retry_seconds: 2,
          keep_pending: true,
          remint: true,
          cancel: true
        }
      end
    end

    def remint_request_id!(pending_payload, new_id:)
      raise ArgumentError, 'pending payload missing' unless pending_payload.is_a?(Hash)
      old = pending_payload['request_id']
      pending_payload['request_id'] = new_id
      { old_request_id: old, new_request_id: new_id }
    end

    def cancel_body(session_id:, request_id:)
      { 'session_id' => session_id, 'request_id' => request_id }
    end

    # User-facing confirm for SketchUp「取消并重来」(export / upload / voxelize only).
    def cancel_restart_warning
      "取消当前同步并重来？\n\n" \
        "将停止提取、上传或后台体素计算。\n" \
        "Minecraft 世界中已经生成的方块会保留，不会自动撤销。\n" \
        "取消后不会自动再同步；请再次点击「立即同步」或「同步所选」。"
    end

    def resolve_cancel_request_id(upload_id:, processing_job:, pending:)
      return upload_id if upload_id && !upload_id.to_s.empty?
      return processing_job if processing_job && !processing_job.to_s.empty?
      payload = pending.is_a?(Array) ? pending[0] : nil
      return nil unless payload.is_a?(Hash)
      id = payload['request_id']
      id && !id.to_s.empty? ? id : nil
    end

    def user_cancelled_error?(error)
      text = error.to_s.downcase
      text.include?('voxel computation cancelled')
    end

    RECOVERY_REQUIRED = 'RECOVERY_REQUIRED'

    def recovery_required?(code: nil, detail: nil)
      code = code.to_s
      detail = detail.to_s
      return true if code == RECOVERY_REQUIRED
      detail.include?('Core recovery failed') || detail.include?('RECOVERY_REQUIRED')
    end

    def on_recovery_required
      {
        action: :storage_fault,
        pause_auto: true,
        keep_pending: true,
        remint: false,
        cancel: false
      }
    end

    # Sticky notice after storage recovery so ordinary "已连接" polls do not wipe it.
    STORAGE_RECOVERED_STICKY_SECONDS = 8
    STORAGE_RECOVERED_NOTICE = '存储已恢复，请重新导出 / 立即同步。'
    # E30-D-R10: Pending still valid — Auto Sync stays off until the user clicks sync.
    RESUME_PENDING_NOTICE = '存储已恢复；自动同步仍关闭，请点击立即同步继续上传。'

    def storage_recovered_notice(reason: nil)
      reason = reason.to_s
      return STORAGE_RECOVERED_NOTICE if reason.empty?
      "#{STORAGE_RECOVERED_NOTICE}（#{reason}）"
    end

    def resume_pending_notice(reason: nil)
      reason = reason.to_s
      return RESUME_PENDING_NOTICE if reason.empty?
      "#{RESUME_PENDING_NOTICE}（#{reason}）"
    end

    # Status reconciliation (D4-R27 / E30-D5.1).
    # Order: Session → Request → same-identity scene_job (complete/computing/failed)
    # → storage_fault read-only → base_revision → staging receive/align.
    # Never remint solely on transient index or engine/upload snapshot skew.
    #
    # scene_upload: Hash from Core /v1/status (preferred). staging_status: legacy alias.
    # client_upload_index: optional SketchUp @upload_index for segment alignment.
    def pending_safe_after_recovery?(pending:, session_id:, core_revision:,
                                     staging_status: nil, scene_job: nil,
                                     scene_upload: nil, client_upload_index: nil,
                                     storage_fault: false)
      payload = pending.is_a?(Array) ? pending[0] : pending
      return { safe: false, action: :clear_pending, reason: 'no_pending' } if payload.nil?
      return { safe: false, action: :clear_pending, reason: 'pending_not_hash' } unless payload.is_a?(Hash)
      sid = payload['session_id'].to_s
      return { safe: false, action: :clear_pending, reason: 'session_mismatch' } if sid.empty? || sid != session_id.to_s
      rid = payload['request_id'].to_s
      return { safe: false, action: :clear_pending, reason: 'request_id_missing' } if rid.empty?

      if scene_job.is_a?(Hash)
        job_rid = (scene_job['request_id'] || scene_job[:request_id]).to_s
        job_sid = (scene_job['session_id'] || scene_job[:session_id]).to_s
        job_state = (scene_job['state'] || scene_job[:state]).to_s.downcase
        same_job = job_rid == rid && !job_rid.empty?
        if same_job && job_state == 'complete'
          if job_sid.empty?
            return { safe: false, action: :clear_pending, reason: 'complete_session_missing' }
          end
          if job_sid != sid
            return { safe: false, action: :clear_pending, reason: 'complete_session_mismatch' }
          end
          return { safe: true, action: :idempotent_complete, reason: 'request_already_complete' }
        end
        # Computing wins over staging TTL/expiry — wait terminal; never remint.
        if same_job && (job_state == 'computing' || job_state == 'cancelling')
          if !job_sid.empty? && job_sid != sid
            return { safe: false, action: :requery, reason: 'computing_session_mismatch' }
          end
          return { safe: true, action: :wait_computing, reason: 'request_computing' }
        end
        if same_job && (job_state == 'failed' || job_state == 'cancelled')
          return { safe: false, action: :clear_pending, reason: "job_#{job_state}" }
        end
        # Foreign computing job while we still hold pending — non-atomic skew; requery.
        if !job_rid.empty? && job_rid != rid && job_state == 'computing'
          return { safe: false, action: :requery, reason: 'engine_upload_skew' }
        end
      end

      # Storage fault: retain pending; read-only; do not burn recovery budget.
      if storage_fault
        return { safe: true, action: :hold_storage_fault, reason: 'storage_fault_hold' }
      end

      base = payload['base_revision']
      return { safe: false, action: :clear_pending, reason: 'base_revision_missing' } if base.nil?
      begin
        base_i = Integer(base)
        core_i = Integer(core_revision)
      rescue ArgumentError, TypeError
        return { safe: false, action: :clear_pending, reason: 'revision_not_integer' }
      end
      if base_i != core_i
        return { safe: false, action: :clear_and_reexport, reason: 'base_revision_stale' }
      end

      upload = scene_upload.is_a?(Hash) ? scene_upload : nil
      status = if upload
                 upload['status'] || upload[:status]
               else
                 staging_status
               end
      # Missing Core field after recovery → fail closed (do not blind-resume).
      if upload.nil? && (staging_status.nil? || staging_status.to_s.empty?)
        return { safe: false, action: :clear_and_reexport, reason: 'staging_status_missing' }
      end

      if upload
        up_sid = (upload['session_id'] || upload[:session_id]).to_s
        up_rid = (upload['request_id'] || upload[:request_id]).to_s
        started = upload.key?('started') ? !!upload['started'] : !!upload[:started]
        if status.nil? || status.to_s.empty?
          if !client_upload_index.nil?
            begin
              if Integer(client_upload_index) == 0 && up_sid.empty? && up_rid.empty?
                return { safe: true, action: :resume_pending, reason: 'not_yet_uploaded' }
              end
            rescue ArgumentError, TypeError
              nil
            end
          end
          return { safe: false, action: :restart_from_zero, reason: 'staging_missing' }
        end
        if up_sid.empty?
          return { safe: false, action: :restart_from_zero, reason: 'staging_session_missing' }
        end
        if up_sid != sid
          return { safe: false, action: :clear_pending, reason: 'staging_session_mismatch' }
        end
        if up_rid.empty?
          return { safe: false, action: :restart_from_zero, reason: 'staging_request_missing' }
        end
        if up_rid != rid
          return { safe: false, action: :restart_from_zero, reason: 'staging_request_mismatch' }
        end
        # Commit accepted / worker started: wait computing even if staging looks expired.
        if started
          return { safe: true, action: :wait_computing, reason: 'upload_started_computing' }
        end
        status_s = status.to_s.downcase
        case status_s
        when 'ok', 'ready', 'present'
          # Valid active staging — proceed to index check below.
        when 'missing', 'lost', 'expired'
          return { safe: false, action: :restart_from_zero, reason: "staging_#{status_s}" }
        when 'corrupt', 'corrupted'
          return { safe: false, action: :cancel_then_remint, reason: 'staging_corrupt' }
        else
          return { safe: false, action: :requery, reason: "staging_unknown:#{status_s}" }
        end
        next_index = upload['next_index'] || upload[:next_index]
        if next_index.nil?
          return { safe: false, action: :restart_from_zero, reason: 'staging_index_missing' }
        end
        unless client_upload_index.nil?
          begin
            client_i = Integer(client_upload_index)
            next_i = Integer(next_index)
            if client_i != next_i
              # Align to Core next_index; keep same request identity (lost part response).
              return {
                safe: true,
                action: :align_upload_index,
                align_index: next_i,
                reason: 'staging_index_align'
              }
            end
          rescue ArgumentError, TypeError
            return { safe: false, action: :requery, reason: 'staging_index_invalid' }
          end
        end
        return { safe: true, action: :resume_pending, reason: 'ok' }
      end

      status_s = status.nil? ? nil : status.to_s.downcase
      case status_s
      when 'ok', 'ready', 'present'
        { safe: true, action: :resume_pending, reason: 'ok' }
      when 'missing', 'lost', 'expired'
        { safe: false, action: :restart_from_zero, reason: "staging_#{status_s}" }
      when 'corrupt', 'corrupted'
        { safe: false, action: :cancel_then_remint, reason: 'staging_corrupt' }
      else
        { safe: false, action: :requery, reason: "staging_unknown:#{status_s}" }
      end
    end

    # D14-02: reverse HTTP faults must not wipe the live scene session/pending.
    def reverse_http_path?(path)
      path.to_s.start_with?('/v1/reverse')
    end

    # Generic 409 clears scene session unless the request is reverse-scoped.
    def clears_scene_session_on_409?(path)
      !reverse_http_path?(path)
    end

    # Generic 400/413 clears pending unless the request is reverse-scoped.
    def clears_scene_pending_on_client_error?(path)
      !reverse_http_path?(path)
    end

    # Structured failure payload for request(..., failure:). Timeouts omit status.
    def http_failure(status: nil, code: nil, message: nil)
      code = code.to_s
      message = message.to_s
      labeled = code.empty? ? message : "#{message} (#{code})"
      text = if status.nil?
               message.empty? ? '核心服务响应超时' : message
             else
               "HTTP #{status}: #{labeled}"
             end
      {
        status: status.nil? ? nil : status.to_i,
        code: code,
        message: message,
        labeled: labeled,
        text: text
      }
    end

    def failure_text(error)
      return error[:text].to_s if error.is_a?(Hash) && error.key?(:text)
      return error[:labeled].to_s if error.is_a?(Hash) && !error[:labeled].to_s.empty?
      return error[:message].to_s if error.is_a?(Hash)
      error.to_s
    end

    # Only explicit cancel success or explicit gone staging/compute may remint.
    # No broad include?('cancel') / include?('404') heuristics.
    def cancel_allows_remint?(status_code, body_code: nil, detail: nil)
      return false if status_code.nil?
      return true if status_code.to_i == 200
      detail = detail.to_s
      return true if status_code.to_i == 409 && detail == CANCEL_GONE_DETAIL
      false
    end

    def cancel_allows_remint_from_failure?(failure)
      return false unless failure.is_a?(Hash)
      return false if failure[:status].nil?
      cancel_allows_remint?(
        failure[:status],
        body_code: failure[:code],
        detail: failure[:message]
      )
    end

    def reset_cycles
      { corrupt: 0, write_fail: 0, restart: 0 }
    end

    # R7-03 / R8-04: bare restart-from-zero Conflicts — keep session/pending; remint when
    # Core identity is gone; out-of-order only resets segment index on the same identity.
    RESTART_FROM_ZERO_CODES = %w[
      SCENE_UPLOAD_RESTARTED
      SCENE_UPLOAD_EXPIRED
      SCENE_SEGMENT_OUT_OF_ORDER
      SCENE_UPLOAD_INCOMPLETE
    ].freeze

    def restart_from_zero?(code:, detail: nil)
      c = code.to_s
      return true if RESTART_FROM_ZERO_CODES.include?(c)
      d = detail.to_s
      d.include?('Upload restarted; resend from segment zero') ||
        d.include?('Scene upload expired; resend from segment zero') ||
        d.include?('Scene segments must arrive in order') ||
        d.include?('Scene upload incomplete')
    end

    # R8-07: share MAX_CYCLES with write_failed / staging_corrupt.
    def on_restart_from_zero(code:, cycles: nil)
      next_cycles = begin
        Integer(cycles || 0) + 1
      rescue ArgumentError, TypeError
        MAX_CYCLES + 1
      end
      remint = code.to_s != 'SCENE_SEGMENT_OUT_OF_ORDER'
      if next_cycles > MAX_CYCLES
        {
          action: :pause,
          cycles: next_cycles,
          pause_auto: true,
          remint: false,
          keep_pending: true,
          retry_seconds: 5
        }
      else
        {
          action: remint ? :remint_from_zero : :reset_index,
          cycles: next_cycles,
          pause_auto: next_cycles >= MAX_CYCLES,
          remint: remint,
          keep_pending: true,
          retry_seconds: 2
        }
      end
    end

    # Inclusive MC Y from SU meters (SU Z → MC Y via anchor_y + scale * (z_m - origin_z)).
    def estimate_mc_y_range(anchor_y:, scale:, origin_z:, min_z_m:, max_z_m:)
      y0 = (anchor_y + scale * (min_z_m - origin_z)).floor
      y1 = (anchor_y + scale * (max_z_m - origin_z)).floor
      lo, hi = [y0, y1].minmax
      { min_y: lo, max_y: hi }
    end

    def height_clip_confirm_text(model_min_y:, model_max_y:, build_min_y:, build_max_y:)
      return nil if build_min_y.nil? || build_max_y.nil?
      return nil if model_min_y >= build_min_y && model_max_y <= build_max_y
      "警告：按当前参考点与比例，模型垂直范围约 Y=#{model_min_y}…#{model_max_y}，" \
        "超出可建筑高度 Y=#{build_min_y}…#{build_max_y}。\n" \
        "超出部分不会生成（继续将裁剪）。可降低比例、下调参考点或拆分模型。"
    end

    def clipped_status_text(clipped:, build_min_y:, build_max_y:)
      n = Integer(clipped || 0)
      return nil if n <= 0
      "已裁剪超出世界高度的 #{n} 格（可建筑 Y=#{build_min_y}…#{build_max_y}）。"
    end

    # Sync pipeline stall watchdog (SU→Core→MC). Seconds without progress token change.
    STALL_SECONDS = {
      'export' => 90,
      'upload' => 60,
      'compute' => 120,
      'place' => 90
    }.freeze

    STAGE_LABELS = {
      'export' => '提取模型',
      'upload' => '上传模型',
      'compute' => '后台计算体素',
      'place' => 'Minecraft 生成方块'
    }.freeze

    def stall_limit_seconds(stage)
      STALL_SECONDS[stage.to_s] || 90
    end

    def stage_label(stage)
      STAGE_LABELS[stage.to_s] || stage.to_s
    end

    # R9-01: cancel must wipe SketchUp incremental baseline (not Minecraft owned/undo).
    def cancel_resets_incremental_baseline
      { mesh_hashes: {}, instance_hashes: {}, color_hashes: {}, replace: true }
    end

    # R10-01: cancel-wait identity binds Session + Request + Connection Generation.
    def cancel_wait_identity(session_id:, request_id:, connection_generation:)
      {
        session_id: session_id.to_s,
        request_id: request_id.to_s,
        connection_generation: Integer(connection_generation)
      }
    end

    # D5-R09: matching scene_upload still receiving for wait request_id.
    def scene_upload_receiving_for_wait?(scene_upload, wait_request:, wait_session:)
      return false unless scene_upload.is_a?(Hash)
      up_rid = (scene_upload['request_id'] || scene_upload[:request_id]).to_s
      up_sid = (scene_upload['session_id'] || scene_upload[:session_id]).to_s
      return false if up_rid.empty? || up_rid != wait_request.to_s
      return false if !up_sid.empty? && up_sid != wait_session.to_s
      status = (scene_upload['status'] || scene_upload[:status]).to_s.downcase
      return false if status.empty?
      return false if %w[cleared cancelled absent none].include?(status)
      # present / receiving / partial / expired-but-not-cleared: staging still held.
      true
    end

    def scene_upload_cleared_for_wait?(scene_upload, wait_request:)
      return true if scene_upload.nil?
      return false unless scene_upload.is_a?(Hash)
      up_rid = (scene_upload['request_id'] || scene_upload[:request_id]).to_s
      # Different / empty request_id ⇒ our staging identity is gone.
      return true if up_rid.empty? || up_rid != wait_request.to_s
      status = (scene_upload['status'] || scene_upload[:status]).to_s.downcase
      %w[cleared cancelled absent none].include?(status)
    end

    # Resolve whether an awaiting cancel-wait should keep blocking sync.
    # Outcomes:
    #   :still_computing / :still_receiving — keep wait
    #   :cancelled — job failed with cancel error (true cancel)
    #   :already_complete — job finished before cancel took effect
    #   :failed — job failed for another reason
    #   :other_job / :job_gone / :session_changed / :stale_connection — clear stale wait
    # D5-R09: handoff terminal needs scene_job terminal OR matching scene_upload cleared;
    # receiving + job=nil alone is not enough.
    def resolve_cancel_wait(wait, job:, session_id:, connection_generation:, scene_upload: nil)
      return { action: :none, outcome: :none } if wait.nil?
      wait_gen = Integer(wait[:connection_generation] || wait['connection_generation'])
      wait_session = (wait[:session_id] || wait['session_id']).to_s
      wait_request = (wait[:request_id] || wait['request_id']).to_s
      current_gen = Integer(connection_generation)
      if wait_gen != current_gen
        return { action: :clear, outcome: :stale_connection }
      end
      if session_id.nil? || session_id.to_s.empty? || wait_session != session_id.to_s
        return { action: :clear, outcome: :session_changed }
      end
      receiving = scene_upload_receiving_for_wait?(
        scene_upload, wait_request: wait_request, wait_session: wait_session
      )
      if job.nil?
        return { action: :keep, outcome: :still_receiving } if receiving
        return { action: :clear, outcome: :job_gone }
      end
      job_session = job['session_id'] || job[:session_id]
      job_request = job['request_id'] || job[:request_id]
      job_state = (job['state'] || job[:state]).to_s.downcase
      job_error = job['error'] || job[:error]
      if job_session.to_s != session_id.to_s
        # Foreign session job: still keep if our staging upload is receiving.
        return { action: :keep, outcome: :still_receiving } if receiving
        return { action: :clear, outcome: :job_gone }
      end
      if job_request.to_s != wait_request
        return { action: :keep, outcome: :still_receiving } if receiving
        return { action: :clear, outcome: :other_job }
      end
      return { action: :keep, outcome: :still_computing } if %w[computing cancelling].include?(job_state)
      if job_state == 'failed' && user_cancelled_error?(job_error)
        return { action: :clear, outcome: :cancelled }
      end
      return { action: :clear, outcome: :already_complete } if job_state == 'complete'
      { action: :clear, outcome: :failed }
    end

    def cancel_wait_message(outcome)
      case outcome
      when :cancelled, :job_gone, :other_job, :session_changed, :stale_connection
        '已取消当前同步；世界中已有方块保留。可再次点同步重来。'
      when :already_complete
        '取消前计算已完成；世界中已有方块保留。可再次点同步。'
      when :failed
        '后台计算已结束；世界中已有方块保留。可再次点同步重来。'
      else
        nil
      end
    end

    def compute_elapsed_progress_text(elapsed_seconds:)
      secs = Integer(elapsed_seconds || 0)
      return '正在后台计算体素' if secs < 60
      minutes = (secs / 60.0).ceil
      "后台计算已运行约 #{minutes} 分钟"
    end

    # Returns nil, or { stage:, elapsed_seconds:, message: } when stalled and not yet warned.
    # R9-03: compute uses stage_started_at (elapsed wall time), not HTTP poll heartbeats.
    def stall_check(stage:, last_progress_at:, now:, already_warned:, stage_started_at: nil)
      return nil if stage.nil? || stage.to_s.empty? || already_warned
      stage_s = stage.to_s
      anchor = if stage_s == 'compute'
                 stage_started_at.nil? ? last_progress_at : stage_started_at
               else
                 last_progress_at
               end
      return nil if anchor.nil?
      elapsed = now.to_f - anchor.to_f
      limit = stall_limit_seconds(stage_s)
      return nil if elapsed < limit
      label = stage_label(stage_s)
      message = if stage_s == 'compute'
                  mins = [(elapsed / 60.0).ceil, 1].max
                  "后台计算已运行约 #{mins} 分钟仍未结束。" \
                    "可点「取消并重来」，或继续等待大型模型。"
                elsif stage_s == 'place'
                  "同步似乎卡住：#{label} 已约 #{elapsed.round} 秒无进展。" \
                    "请在游戏里暂停生成后再继续；仍不动可点「取消并重来」。"
                else
                  "同步似乎卡住：#{label} 已约 #{elapsed.round} 秒无进展。" \
                    "可点「取消并重来」，或继续等待大型模型。"
                end
      {
        stage: stage_s,
        elapsed_seconds: elapsed.round,
        message: message
      }
    end
  end
end
