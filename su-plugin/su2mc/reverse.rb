# frozen_string_literal: true
require 'uri'
module SU2MC
  class << self
    def receive_reverse(job_id)
      return if @busy || @exporting || @starting || @importing
      unless @model && @document_token
        report('Minecraft 导入待接收：请先绑定并激活同步文档。')
        return
      end
      active = Sketchup.active_model
      active_token = DocumentLifecycle.document_token(active)
      unless DocumentLifecycle.reverse_import_allowed?(@document_token, active_token)
        report('Minecraft 模型已准备好，请切回绑定文档后接收。')
        return
      end
      model = @model
      if model.active_path
        report('Minecraft 导入待接收：请先退出组 / 组件编辑。')
        return
      end
      # D14-02: scoped failure — never fall through to generic 409/400 session clear.
      reverse_failure = proc { |error|
        text = error.is_a?(Hash) ? (error[:text] || error[:message]).to_s : error.to_s
        report("Minecraft 导入失败：#{text.empty? ? '服务拒绝' : text}；数据保留，可稍后重试。")
      }
      request(
        "/v1/reverse?session=#{URI.encode_www_form_component(@session.to_s)}",
        failure: reverse_failure
      ) do |data|
        next unless data['job_id'] == job_id
        unless DocumentLifecycle.reverse_import_allowed?(
          @document_token, DocumentLifecycle.document_token(Sketchup.active_model)
        ) && Sketchup.active_model.equal?(@model) && model.active_path.nil?
          next report('Minecraft 模型已准备好，请切回绑定文档后接收。')
        end
        begin
          import_reverse_mesh(model, data)
          request('/v1/reverse/ack', {
            'session_id' => @session,
            'job_id' => job_id
          }, failure: reverse_failure) do |_reply|
            report("Minecraft 导入完成：#{data['stats']['blocks']} 方块 → #{data['faces'].length} 个合并面。")
          end
        rescue StandardError => error
          report("Minecraft 导入失败：#{error.message}；数据保留，可稍后重试。")
        end
      end
    end

    def import_reverse_mesh(model, data)
      # Durable receipt: reverse_session + reverse_job (not runtime object_id).
      session_id = @session.to_s
      job_id = data['job_id']
      existing = model.entities.grep(Sketchup::Group).find do |g|
        DocumentLifecycle.reverse_duplicate?(
          [{
            reverse_job: g.get_attribute('SU2MC', 'reverse_job'),
            reverse_session: g.get_attribute('SU2MC', 'reverse_session')
          }],
          job_id,
          session_id
        )
      end
      return existing if existing
      raise '导入数据超过 100,000 面限制' unless data['faces'].is_a?(Array) && data['faces'].length <= 100_000
      raise '请退出组 / 组件编辑后接收' if model.active_path
      @importing = true
      model.start_operation('Import Minecraft Area', true)
      operation = true
      group = model.entities.add_group
      group.name = "Minecraft · 半径 #{data['radius']} 格"
      group.set_attribute('SU2MC', 'reverse_job', job_id)
      group.set_attribute('SU2MC', 'reverse_session', session_id)
      group.set_attribute('SU2MC', 'reverse_import', true)
      group.set_attribute('SU2MC', 'minecraft_anchor', data['anchor'])
      group.set_attribute('SU2MC', 'dimension', data['dimension'])
      group.set_attribute('SU2MC', 'blocks_per_meter', @scale)
      materials = data['materials'].to_h do |block, color|
        name = "SU2MC · #{block}"
        material = model.materials[name]
        material = nil if material && [material.color.red, material.color.green, material.color.blue] != color
        material ||= model.materials.add(name)
        material.color = Sketchup::Color.new(*color)
        [block, material]
      end
      unit = 1.0 / (@scale * METERS)
      group.entities.build do |builder|
        data['faces'].each do |entry|
          # MC X,Y,Z -> SU X,-Z,Y; this rotation preserves outward winding.
          points = entry['points'].map { |x,y,z| Geom::Point3d.new(x*unit, -z*unit, y*unit) }
          face = builder.add_face(points)
          next unless face
          face.material = materials.fetch(entry['block'])
          face.back_material = face.material
        end
      end
      model.commit_operation
      operation = false
      group
    rescue StandardError
      model.abort_operation if operation
      raise
    ensure
      @importing = false
    end
  end
end
