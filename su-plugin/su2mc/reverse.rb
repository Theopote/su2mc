# frozen_string_literal: true
module SU2MC
  class << self
    def receive_reverse(job_id)
      return if @busy || @exporting || @starting || @importing
      model = Sketchup.active_model
      if model.active_path
        report('Minecraft 导入待接收：请先退出组 / 组件编辑。')
        return
      end
      request("/v1/reverse?session=#{@session}") do |data|
        next unless data['job_id'] == job_id
        next report('Minecraft 导入待接收：模型已切换，请稍后重试。') unless Sketchup.active_model == model && model.active_path.nil?
        begin
          import_reverse_mesh(model, data)
          request('/v1/reverse/ack', { 'session_id' => @session, 'job_id' => job_id }) do |_reply|
            report("Minecraft 导入完成：#{data['stats']['blocks']} 方块 → #{data['faces'].length} 个合并面。")
          end
        rescue StandardError => error
          report("Minecraft 导入失败：#{error.message}；数据保留，可稍后重试。")
        end
      end
    end

    def import_reverse_mesh(model, data)
      # Receipt retries must not create duplicate groups when an ACK was lost.
      existing = model.entities.grep(Sketchup::Group).find { |g| g.get_attribute('SU2MC', 'reverse_job') == data['job_id'] }
      return existing if existing
      raise '导入数据超过 12,000 面限制' unless data['faces'].is_a?(Array) && data['faces'].length <= 12_000
      raise '请退出组 / 组件编辑后接收' if model.active_path
      @importing = true
      model.start_operation('Import Minecraft Area', true)
      operation = true
      group = model.entities.add_group
      group.name = "Minecraft · 半径 #{data['radius']} 格"
      group.set_attribute('SU2MC', 'reverse_job', data['job_id'])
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
