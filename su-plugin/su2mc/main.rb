# frozen_string_literal: true
require 'sketchup.rb'
require 'json'
require 'digest'
require 'securerandom'

module SU2MC
  METERS = 0.0254
  IDENTITY = Geom::Transformation.new

  class Changes < Sketchup::ModelObserver
    def onTransactionCommit(_model); SU2MC.changed; end
    def onTransactionUndo(_model); SU2MC.changed; end
    def onTransactionRedo(_model); SU2MC.changed; end
    def onActivePathChanged(_model); SU2MC.changed; end
    def onEraseAll(_model); SU2MC.changed; end
  end

  class << self
    def boot
      @status = '先启动核心服务，在 Minecraft 用同步工具拾取原点并连接。'
      @auto = false
      @dirty = false
      @generation = 0
      @scale = Float(Sketchup.read_default('SU2MC', 'scale', 1.0)) rescue 1.0
      @scale = 1.0 unless @scale.finite? && @scale.between?(0.01, 100)
      @block = Sketchup.read_default('SU2MC', 'block', 'minecraft:white_concrete')
      @origin = [0.0, 0.0, 0.0]
      @minecraft_anchor = nil
      @revision = 0
      @mesh_hashes = {}
      @instance_hashes = {}
      @roots = []
      @observer = Changes.new
      @pairing_path = File.join(ENV.fetch('USERPROFILE', Dir.home), '.su2mc', 'connection.json')
      commands = [
        ['设置与连接', 'panel', proc { show_panel }],
        ['同步所选组 / 组件', 'selection', proc { select_roots }],
        ['立即同步', 'sync', proc { sync_now }],
        ['自动同步 开 / 关', 'auto', proc { toggle_auto }]
      ]
      menu = UI.menu('Extensions').add_submenu('SU2MC')
      @toolbar = UI::Toolbar.new('SU2MC')
      commands.each do |label, icon, action|
        command = UI::Command.new(label, &action)
        command.tooltip = "SU2MC · #{label}"
        command.status_bar_text = label
        command.small_icon = File.join(__dir__, 'icons', "#{icon}.svg")
        command.large_icon = command.small_icon
        menu.add_item(command)
        @toolbar.add_item(command)
      end
      @toolbar.get_last_state == TB_NEVER_SHOWN ? @toolbar.show : @toolbar.restore
      @timer = UI.start_timer(0.35, true) do
        if @auto && @dirty && !@busy && !@exporting && @model == Sketchup.active_model && @model.active_path.nil?
          sync_now
        end
      end
    end

    def changed
      @generation += 1
      @dirty = true
    end

    def toggle_auto
      @auto = !@auto
      changed
      refresh
    end

    def show_panel
      if @dialog && @dialog.visible?
        @dialog.bring_to_front
        return
      end
      @dialog = UI::HtmlDialog.new(dialog_title: 'SU2MC · 设置与连接', preferences_key: 'SU2MC',
                                   scrollable: true, resizable: true, width: 480, height: 760,
                                   style: UI::HtmlDialog::STYLE_DIALOG)
      @dialog.set_file(File.join(__dir__, 'panel.html'))
      @dialog.add_action_callback('ready') { |_ctx| refresh }
      @dialog.add_action_callback('connect') { |_ctx| connect }
      @dialog.add_action_callback('pairing') do |_ctx|
        chosen = UI.openpanel('选择核心服务 connection.json', File.dirname(@pairing_path), 'JSON|*.json||')
        @pairing_path = chosen if chosen
        connect if chosen
      end
      @dialog.add_action_callback('select') { |_ctx| select_roots }
      @dialog.add_action_callback('sync') { |_ctx| sync_now }
      @dialog.add_action_callback('auto') { |_ctx| toggle_auto }
      @dialog.add_action_callback('settings') do |_ctx, scale, block|
        next report('正在处理，请稍候再修改设置。') if @busy || @exporting
        number = Float(scale) rescue 0
        if number.between?(0.01, 100) && block.match?(/\Aminecraft:[a-z_]+\z/)
          @scale = number; @block = block; changed
          Sketchup.write_default('SU2MC', 'scale', @scale)
          Sketchup.write_default('SU2MC', 'block', @block)
          @status = '设置已保存，点击立即同步应用。'
        else
          @status = '比例必须为 0.01–100 方块/米。'
        end
        refresh
      end
      @dialog.show
    end

    def refresh
      return unless @dialog && @dialog.visible?
      data = { status: @status, auto: @auto, scale: @scale, block: @block,
               roots: @roots.length, revision: @revision, busy: !!(@busy || @exporting),
               anchor: @minecraft_anchor, origin: @origin }
      @dialog.execute_script("window.update(#{JSON.generate(data)})")
    end

    def report(message)
      @status = message
      Sketchup.status_text = "SU2MC: #{message}"
      refresh
    end

    def request(path, payload = nil, &callback)
      pairing = JSON.parse(File.read(@pairing_path, encoding: 'UTF-8'))
      port = Integer(pairing.fetch('port'))
      raise '配对端口无效' unless port.between?(1, 65_535)
      method = payload ? Sketchup::Http::POST : Sketchup::Http::GET
      req = Sketchup::Http::Request.new("http://127.0.0.1:#{port}#{path}", method)
      req.headers = { 'Authorization' => "Bearer #{pairing.fetch('token')}", 'Content-Type' => 'application/json' }
      req.body = JSON.generate(payload) if payload
      if payload && req.body.bytesize > 8 * 1024 * 1024
        raise '数据超过预览版 8 MiB 上限，请减少同步范围。'
      end
      @busy = true
      @request = req
      req.start do |_request, response|
        @busy = false
        begin
          body = JSON.parse(response.body.to_s)
          if response.status_code == 200
            callback.call(body)
          else
            if response.status_code == 409
              @session = nil; @pending = nil
            elsif [400, 413].include?(response.status_code)
              @pending = nil; @dirty = true
            end
            report("服务拒绝: #{body['error'] || response.status_code}。必要时重新连接。")
            @auto = false
          end
        rescue StandardError => e
          @auto = false
          report("连接中断: #{e.message}。点击立即同步可重试同一请求。")
        ensure
          refresh
        end
      end
    rescue StandardError => e
      @busy = false
      @auto = false
      report("连接失败: #{e.message}。请启动核心服务或选择配对文件。")
    end

    def connect(&after)
      return if @busy || @exporting
      request('/v1/status') do |data|
        binding = data['binding']
        if binding.nil?
          @minecraft_anchor = nil
          report('核心服务已就绪；请先在 Minecraft 用同步工具拾取原点，再连接本机服务。')
          next
        end
        if @session != binding['session_id']
          @session = binding['session_id']; @mesh_hashes = {}; @instance_hashes = {}
          @pending = nil; @replace = true
        elsif @revision != data['revision'] && @pending.nil?
          @mesh_hashes = {}; @instance_hashes = {}; @replace = true
        end
        @revision = data['revision']
        @minecraft_anchor = binding['anchor']
        report("已连接游戏，锚点 #{binding['anchor'].join(', ')}。")
        after.call if after
      end
    end

    def select_roots
      return report('正在处理，请稍候。') if @busy || @exporting
      model = Sketchup.active_model
      return report('请退出组/组件编辑模式，再选择顶层组或组件。') unless model.active_path.nil?
      roots = model.selection.select { |e| e.is_a?(Sketchup::Group) || e.is_a?(Sketchup::ComponentInstance) }
      return report('请先选择至少一个组或组件；散面请先成组。') if roots.empty?
      @model.remove_observer(@observer) if @model && @model != model
      model.add_observer(@observer) if @model != model
      @model = model; @roots = roots
      # The global model origin is fixed; never re-center on the selected bounds.
      @origin = [0.0, 0.0, 0.0]
      @mesh_hashes = {}; @instance_hashes = {}; @replace = true; @pending = nil
      changed
      connect { sync_now }
    end

    def sync_now
      return report('正在处理，请稍候。') if @busy || @exporting
      return report('请先点击“同步所选”，绑定一个组或组件。') unless @model
      return report('同步暂停：请切回已绑定的 SketchUp 文档。') unless @model == Sketchup.active_model
      return report('请退出组/组件编辑模式，随后自动同步会继续。') unless @model.active_path.nil?
      return connect { sync_now } unless @session
      return send_pending if @pending
      @exporting = true
      @dirty = false
      generation = @generation
      report('正在提取模型…')
      fiber = Fiber.new do
        meshes = {}; instances = {}
        @face_count = 0
        @roots.each { |root| collect(root, IDENTITY, [], meshes, instances) if root.valid? }
        [meshes, instances]
      end
      timer = nil
      timer = UI.start_timer(0.01, true) do
        begin
          if generation != @generation || @model != Sketchup.active_model || !@model.active_path.nil?
            UI.stop_timer(timer); @exporting = false; @dirty = true
            report('模型已变化，等待下一次同步。')
            next
          end
          result = fiber.resume
          next if fiber.alive?
          UI.stop_timer(timer); @exporting = false
          prepare_payload(*result)
        rescue StandardError => e
          UI.stop_timer(timer); @exporting = false; @auto = false
          report("导出失败: #{e.message}")
        end
      end
    end

    def collect(entity, parent_transform, path, meshes, instances)
      return if entity.hidden? || !entity.layer.visible?
      definition = entity.definition
      transform = parent_transform * entity.transformation
      path = path + [entity.persistent_id.to_s]
      key = "definition-#{definition.persistent_id}"
      unless meshes.key?(key)
        vertices = []; triangles = []
        definition.entities.grep(Sketchup::Face).each do |face|
          next if face.hidden? || !face.layer.visible?
          mesh = face.mesh(0)
          offset = vertices.length
          mesh.points.each { |p| vertices << [p.x*METERS, p.y*METERS, p.z*METERS] }
          mesh.polygons.each do |polygon|
            raise '遇到非三角网格' unless polygon.length == 3
            triangles << polygon.map { |index| offset + index.abs - 1 }
          end
          @face_count += 1
          raise '模型面数超过 50,000，请缩小选择范围。' if @face_count > 50_000
          raise '单个网格过大，请拆分组。' if triangles.length > 50_000
          Fiber.yield if (@face_count % 100).zero?
        end
        meshes[key] = { 'vertices' => vertices, 'triangles' => triangles }
      end
      unless meshes[key]['triangles'].empty?
        raw = transform.to_a
        matrix = (0...4).flat_map { |r| (0...4).map { |c| raw[c*4+r] } }
        [3, 7, 11].each { |i| matrix[i] *= METERS }
        instances[path.join('/')] = { 'mesh_id' => key, 'transform' => matrix }
      end
      raise '实例超过 1,000，请缩小选择范围。' if instances.length > 1000
      definition.entities.each do |child|
        collect(child, transform, path, meshes, instances) if child.is_a?(Sketchup::Group) || child.is_a?(Sketchup::ComponentInstance)
      end
      Fiber.yield
    end

    def prepare_payload(meshes, instances)
      mesh_hashes = meshes.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
      instance_hashes = instances.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
      payload = { 'session_id' => @session, 'request_id' => SecureRandom.uuid,
                  'base_revision' => @revision, 'replace' => !!@replace,
                  'scale' => @scale, 'block' => @block, 'origin' => @origin,
                  'meshes' => meshes.select { |k, _| @replace || mesh_hashes[k] != @mesh_hashes[k] },
                  'instances' => instances.select { |k, _| @replace || instance_hashes[k] != @instance_hashes[k] },
                  'deleted' => @instance_hashes.keys - instance_hashes.keys }
      @pending = [payload, mesh_hashes, instance_hashes]
      send_pending
    end

    def send_pending
      pending = @pending
      report('正在计算和提交增量…')
      request('/v1/scene', pending[0]) do |data|
        @mesh_hashes = pending[1]; @instance_hashes = pending[2]
        @revision = data['revision']; @pending = nil; @replace = false
        report("模型已提交：目标 #{data['target_blocks']} 方块，待写入 #{data['pending']}，冲突 #{data['conflicts']}。")
      end
    end
  end

  unless file_loaded?(__FILE__)
    boot
    file_loaded(__FILE__)
  end
end
