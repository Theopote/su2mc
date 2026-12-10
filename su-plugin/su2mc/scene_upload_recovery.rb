# frozen_string_literal: true

module SU2MC
  # Pure helpers for Scene part/commit recovery (E27-R06). SketchUp UI calls these;
  # headless tests assert decisions and remint sequences without SketchUp::Http.
  module SceneUploadRecovery
    MAX_CYCLES = 3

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

    # Conflict / gone cancel responses still allow remint (staging already cleared).
    def cancel_allows_remint?(status_code, body_code: nil, detail: nil)
      return true if status_code.to_i == 200
      detail = detail.to_s
      code = body_code.to_s
      return true if status_code.to_i == 409 && (
        detail.include?('No matching scene') ||
        detail.include?('cancel') ||
        code == 'SCENE_STAGING_CORRUPT' ||
        detail.include?('not found') ||
        detail.include?('Upload restarted')
      )
      false
    end

    def reset_cycles
      { corrupt: 0, write_fail: 0 }
    end

    # R7-03: bare restart-from-zero Conflicts — keep session/pending; remint when Core
    # identity is gone; out-of-order only resets segment index on the same identity.
    RESTART_FROM_ZERO_CODES = %w[
      SCENE_UPLOAD_RESTARTED
      SCENE_UPLOAD_EXPIRED
      SCENE_SEGMENT_OUT_OF_ORDER
    ].freeze

    def restart_from_zero?(code:, detail: nil)
      c = code.to_s
      return true if RESTART_FROM_ZERO_CODES.include?(c)
      d = detail.to_s
      d.include?('Upload restarted; resend from segment zero') ||
        d.include?('Scene upload expired; resend from segment zero') ||
        d.include?('Scene segments must arrive in order')
    end

    def on_restart_from_zero(code:)
      remint = code.to_s != 'SCENE_SEGMENT_OUT_OF_ORDER'
      {
        action: remint ? :remint_from_zero : :reset_index,
        remint: remint,
        keep_pending: true,
        retry_seconds: 2
      }
    end
  end
end
