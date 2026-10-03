# frozen_string_literal: true
require 'sketchup.rb'
require 'json'
require 'digest'
require 'securerandom'
require_relative 'service'

module SU2MC
  METERS = 0.0254
  IDENTITY = Geom::Transformation.new
  VERSION = '0.5.0'

  class Changes < Sketchup::ModelObserver
    def onTransactionCommit(_model); SU2MC.changed; end
    def onTransactionUndo(_model); SU2MC.changed; end
    def onTransactionRedo(_model); SU2MC.changed; end
    def onActivePathChanged(_model); SU2MC.changed; end
    def onEraseAll(_model); SU2MC.changed; end
  end

  PALETTES = %w[all full_cube stable concrete wool glazed_terracotta stone wood earth terracotta glass metal plants lighting functional partial fluids].to_h { |id| [id, [id]] }.freeze

  class MaterialChanges < Sketchup::MaterialsObserver
    def onMaterialChange(_materials, _material); SU2MC.changed; end
    def onMaterialRemove(_materials, _material); SU2MC.changed; end
  end

  class GeometryChanges < Sketchup::EntitiesObserver
    def onElementAdded(_entities, _entity); SU2MC.changed; end
    def onElementModified(_entities, _entity); SU2MC.changed; end
    def onElementRemoved(_entities, _id); SU2MC.changed; end
    def onEraseEntities(_entities); SU2MC.changed; end
  end

  class << self
    def boot
      @status = '点击启动并连接，再用游戏中的同步工具右键设置参考点。'
      @auto = false
      @dirty = false
      @generation = 0
      @scale = Float(Sketchup.read_default('SU2MC', 'scale', 1.0)) rescue 1.0
      @scale = 1.0 unless @scale.finite? && @scale.between?(0.01, 100)
      @block = Sketchup.read_default('SU2MC', 'block', 'minecraft:white_concrete')
      @mode = Sketchup.read_default('SU2MC', 'mode', 'single')
      @palette = Sketchup.read_default('SU2MC', 'palette', 'stable')
      @mode = 'single' unless %w[single color].include?(@mode)
      @palette = 'stable' unless PALETTES.key?(@palette)
      @material_observer = MaterialChanges.new
      @color_matches = []
      @palette_categories = []
      @candidate_count = nil
      @origin = [0.0, 0.0, 0.0]
      @minecraft_anchor = nil
      @starting = false
      @core_ready = false
      @revision = 0
      @color_hashes = {}; @mesh_hashes = {}
      @instance_hashes = {}
      @roots = []
      @scope = 'model'
      @watched_entities = []
      @geometry_observer = GeometryChanges.new
      @observer = Changes.new
      @pairing_path = File.join(ENV.fetch('USERPROFILE', Dir.home), '.su2mc', 'connection.json')
      commands = [
        ['设置与连接', 'panel', proc { show_panel }],
        ['启动并连接', 'sync', proc { start_service }],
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
        if @auto && @dirty && !@busy && !@exporting && !@starting &&
            @model == Sketchup.active_model && Time.now >= (@retry_at || Time.at(0)) &&
            Time.now - (@last_change || Time.at(0)) >= 0.35
          sync_now
        end
      end
    end

    def changed
      @generation += 1
      @dirty = true
      @last_change = Time.now
    end

    def toggle_auto
      return report('正在处理，请稍候。') if @busy || @exporting || @starting
      @auto = !@auto
      bind_model(Sketchup.active_model) unless @model
      changed
      report(@auto ? '自动同步已开启；建模操作完成后自动更新。' : '自动同步已关闭。')
      refresh
    end

    def bind_model(model)
      if @model && @model != model
        @model.remove_observer(@observer)
        @model.materials.remove_observer(@material_observer)
        @watched_entities.each { |entities| entities.remove_observer(@geometry_observer) rescue nil }
        @watched_entities = []
      end
      if @model != model
        model.add_observer(@observer)
        model.materials.add_observer(@material_observer)
      end
      @model = model
      watch_geometry
    end

    def watch_geometry
      ([@model.entities] + @model.definitions.map(&:entities)).each do |entities|
        next if @watched_entities.include?(entities)
        entities.add_observer(@geometry_observer)
        @watched_entities << entities
      end
    end

    def set_scope(scope)
      return if @busy || @exporting || @starting
      return unless %w[model selection].include?(scope)
      if scope == 'selection'
        select_roots
      else
        @scope = 'model'
        bind_model(Sketchup.active_model)
        @pending = nil; @color_hashes = {}; @mesh_hashes = {}; @instance_hashes = {}; @replace = true
        changed
        report('同步范围：整个模型，包括散面和新建对象。')
      end
    end

    def show_panel
      if @dialog && @dialog.visible?
        @dialog.bring_to_front
        return
      end
      @dialog = UI::HtmlDialog.new(dialog_title: 'SU2MC · 模型同步', preferences_key: 'SU2MC.compact.v03',
                                   scrollable: true, resizable: true, width: 400, height: 490,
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
      @dialog.add_action_callback('select') { |_ctx| select_roots }
      @dialog.add_action_callback('sync') { |_ctx| sync_now }
      @dialog.add_action_callback('auto') { |_ctx| toggle_auto }
      @dialog.add_action_callback('scope') { |_ctx, scope| set_scope(scope) }
      @dialog.add_action_callback('settings') do |_ctx, scale, block, mode, palette|
        next report('正在处理，请稍候再修改设置。') if @busy || @exporting
        number = Float(scale) rescue 0
        if %w[single color].include?(mode) && PALETTES.key?(palette) && number.between?(0.01, 100) && block.match?(/\Aminecraft:[a-z_]+\z/)
          @scale = number; @block = block; @mode = mode; @palette = palette; changed
          Sketchup.write_default('SU2MC', 'scale', @scale)
          Sketchup.write_default('SU2MC', 'block', @block)
          Sketchup.write_default('SU2MC', 'mode', @mode)
          Sketchup.write_default('SU2MC', 'palette', @palette)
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
      data = { status: @status, auto: @auto, scale: @scale, block: @block, mode: @mode, palette: @palette,
               roots: @roots.length, revision: @revision, busy: !!(@busy || @exporting || @starting),
               anchor: @minecraft_anchor, origin: @origin, core_ready: @core_ready, scope: @scope,
               color_matches: @color_matches, palette_categories: @palette_categories, candidate_count: @candidate_count }
      @dialog.execute_script("window.update(#{JSON.generate(data)})")
    end

    def report(message)
      @status = message
      Sketchup.status_text = "SU2MC: #{message}"
      refresh
    end

    def request(path, payload = nil, failure: nil, &callback)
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
        raise '数据超过预览版 8 MiB 上限，请减少同步范围。'
      end
      @busy = true
      @request = req
      finished = false
      timeout_timer = nil
      if path == '/v1/status'
        timeout_timer = UI.start_timer(4, false) do
          unless finished
            finished = true
            req.cancel
            @busy = false
            @core_ready = false
            failure ? failure.call('核心服务响应超时') : report('服务未响应，点击启动并连接重试。')
          end
        end
      end
      req.start do |_request, response|
        next if finished
        finished = true
        UI.stop_timer(timeout_timer) if timeout_timer
        @busy = false
        begin
          raise '核心服务尚未响应' unless response && response.status_code >= 100
          body = JSON.parse(response.body.to_s)
          if response.status_code == 200
            callback.call(body)
          else
            if failure
              failure.call("HTTP #{response.status_code}: #{body['error']}")
              next
            end
            if response.status_code == 409
              @session = nil; @pending = nil
            elsif [400, 413].include?(response.status_code)
              @pending = nil; @dirty = true
            end
            if response.status_code == 403 && body['error'].to_s.include?('Browser requests')
              @session = nil; @pending = nil; @core_ready = false
              @dirty = true
              @retry_at = Time.now + 5
              report('检测到旧核心服务，正在切换到新版…')
              UI.start_timer(0.1, false) { start_service }
            else
              @dirty = true; @retry_at = Time.now + 5
              fatal = [400, 413].include?(response.status_code)
              @auto = false if fatal
              report("服务拒绝: #{body['error'] || response.status_code}。#{fatal ? '请修正模型或设置后重新开启自动同步。' : '自动同步保留，稍后重试。'}")
            end
          end
        rescue StandardError => e
          if failure
            failure.call(e.message)
            next
          end
          @dirty = true; @retry_at = Time.now + 5
          report("连接中断: #{e.message}。点击立即同步可重试同一请求。")
        ensure
          refresh
        end
      end
    rescue StandardError => e
      UI.stop_timer(timeout_timer) if defined?(timeout_timer) && timeout_timer
      @busy = false
      return failure.call(e.message) if failure
      @dirty = true; @retry_at = Time.now + 5
      @core_ready = false
      report("连接失败: #{e.message}。点击启动并连接重试。")
    end

    def start_service
      return report('正在启动或处理，请稍候。') if @starting || @busy || @exporting
      # Normal flow always uses the shared Windows profile, not a stale test file.
      @pairing_path = File.join(ENV.fetch('USERPROFILE', Dir.home), '.su2mc', 'connection.json')
      @starting = true
      report('正在检查本机服务…')
      request('/v1/status', failure: proc { |error| launch_service(error) }) do |data|
        if data['core_version'] != VERSION
          launch_service('UPGRADE')
          next
        end
        @starting = false
        accept_status(data)
      end
    end

    def launch_service(error)
      upgrade = error == 'UPGRADE' || error.include?('Browser requests')
      if error.start_with?('HTTP ') && !upgrade
        @starting = false
        return report('服务已响应但版本或配对不匹配；请退出旧核心服务并更新 RBZ，再重试。')
      end
      port = 28761
      if File.file?(@pairing_path)
        port = Integer(JSON.parse(File.read(@pairing_path))['port']) rescue 28761
      end
      port = Service.available_port if upgrade
      Service.launch(port)
      @startup_deadline = Time.now + 15
      report('正在后台启动本机服务…')
      wait_for_service
    rescue StandardError => e
      @starting = false
      report("启动失败：#{e.message}")
    end

    def wait_for_service
      UI.start_timer(0.5, false) do
        request('/v1/status', failure: proc { |error|
          if Time.now < @startup_deadline
            wait_for_service
          else
            @starting = false
            report('启动未成功。检查高级设置中的 Python 路径及用户目录 .su2mc/core.log。')
          end
        }) do |data|
          @starting = false
          accept_status(data)
        end
      end
    end

    def connect(&after)
      return if @busy || @exporting || @starting
      request('/v1/status') do |data|
        if data['core_version'] != VERSION
          @starting = true
          launch_service('UPGRADE')
          next
        end
        accept_status(data, &after)
      end
    end

    def accept_status(data, &after)
        @core_ready = true
        @color_matches = data['color_matches'] || []
        @palette_categories = data['palette_categories'] || []
        @candidate_count = data['candidate_count']
        binding = data['binding']
        if binding.nil?
          @minecraft_anchor = nil
          @session = nil
          @retry_at = Time.now + 2
          return report('服务已启动；在 Minecraft 用同步工具右键一个方块设置参考点。')
        end
        if @session != binding['session_id']
          @session = binding['session_id']; @color_hashes = {}; @mesh_hashes = {}; @instance_hashes = {}
          @pending = nil; @replace = true
        elsif @revision != data['revision'] && @pending.nil?
          @color_hashes = {}; @mesh_hashes = {}; @instance_hashes = {}; @replace = true
        end
        @revision = data['revision']
        @minecraft_anchor = binding['anchor']
        report("已连接 · 模型参考点 #{binding['anchor'].join(', ')}")
        after.call if after
    end

    def select_roots
      return report('正在处理，请稍候。') if @busy || @exporting
      model = Sketchup.active_model
      return report('请退出组/组件编辑模式，再选择顶层组或组件。') unless model.active_path.nil?
      roots = model.selection.select { |e| e.is_a?(Sketchup::Group) || e.is_a?(Sketchup::ComponentInstance) }
      return report('请先选择至少一个组或组件；散面请先成组。') if roots.empty?
      bind_model(model); @roots = roots; @scope = 'selection'
      # The global model origin is fixed; never re-center on the selected bounds.
      @origin = [0.0, 0.0, 0.0]
      @color_hashes = {}; @mesh_hashes = {}; @instance_hashes = {}; @replace = true; @pending = nil
      changed
      connect { sync_now }
    end

    def sync_now
      return report('正在处理，请稍候。') if @busy || @exporting
      bind_model(Sketchup.active_model) unless @model
      return report('同步暂停：请切回已绑定的 SketchUp 文档。') unless @model == Sketchup.active_model
      return connect { sync_now } unless @session
      return send_pending if @pending
      @exporting = true
      @dirty = false
      generation = @generation
      active_path = (@model.active_path || []).map(&:persistent_id)
      @export_model = @model
      @edit_inverse = @model.edit_transform.inverse
      watch_geometry
      report('正在提取模型…')
      fiber = Fiber.new do
        meshes = {}; instances = {}
        @face_count = 0
        if @scope == 'model'
          collect_definition(@model, IDENTITY, ['model'], meshes, instances)
        else
          @roots.each { |root| collect(root, IDENTITY, [], meshes, instances) if root.valid? }
        end
        [meshes, instances]
      end
      timer = nil
      timer = UI.start_timer(0.01, true) do
        begin
          if generation != @generation || @model != Sketchup.active_model || active_path != (@model.active_path || []).map(&:persistent_id)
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

    def collect(entity, parent_transform, path, meshes, instances, adjustment = IDENTITY, inherited = nil)
      return if entity.hidden? || !entity.layer.visible?
      definition = entity.definition
      transform = parent_transform * adjustment * entity.transformation
      path = path + [entity.persistent_id.to_s]
      collect_definition(definition, transform, path, meshes, instances, material_rgb(entity.material) || inherited)
    end

    def collect_definition(definition, transform, path, meshes, instances, inherited = nil)
      key = definition.is_a?(Sketchup::Model) ? 'model-geometry' : "definition-#{definition.persistent_id}"
      adjustment = @export_model && definition.entities == @export_model.active_entities ? @edit_inverse : IDENTITY
      # SketchUp bakes the edit transform into the active definition and makes
      # the open-path instance transforms identity. Restore the mesh frame and
      # its instance transform together, including other shared instances.
      transform = transform * adjustment.inverse
      unless meshes.key?(key)
        vertices = []; triangles = []; colors = []
        definition.entities.grep(Sketchup::Face).sort_by(&:persistent_id).each do |face|
          next if face.hidden? || !face.layer.visible?
          mesh = face.mesh(0)
          offset = vertices.length
          mesh.points.each do |point|
            p = point.transform(adjustment)
            vertices << [p.x*METERS, p.y*METERS, p.z*METERS]
          end
          mesh.polygons.each do |polygon|
            raise '遇到非三角网格' unless polygon.length == 3
            triangles << polygon.map { |index| offset + index.abs - 1 }
            colors << material_rgb(face.material || face.back_material)
          end
          @face_count += 1
          raise '模型面数超过 50,000，请缩小选择范围。' if @face_count > 50_000
          raise '单个网格过大，请拆分组。' if triangles.length > 50_000
          Fiber.yield if (@face_count % 100).zero?
        end
        meshes[key] = { 'vertices' => vertices, 'triangles' => triangles, 'colors' => colors }
      end
      unless meshes[key]['triangles'].empty?
        raw = transform.to_a
        matrix = (0...4).flat_map { |r| (0...4).map { |c| raw[c*4+r] } }
        [3, 7, 11].each { |i| matrix[i] *= METERS }
        instances[path.join('/')] = { 'mesh_id' => key, 'transform' => matrix, 'color' => inherited }
      end
      raise '实例超过 1,000，请缩小选择范围。' if instances.length > 1000
      definition.entities.each do |child|
        collect(child, transform, path, meshes, instances, adjustment, inherited) if child.is_a?(Sketchup::Group) || child.is_a?(Sketchup::ComponentInstance)
      end
      Fiber.yield
    end

    def material_rgb(material)
      return nil unless material
      color = material.color
      [color.red, color.green, color.blue]
    end

    def prepare_payload(meshes, instances)
      mesh_hashes = meshes.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v.reject { |k, _| k == 'colors' })) }
      color_hashes = meshes.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v['colors'])) }
      instance_hashes = instances.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
      payload = { 'session_id' => @session, 'request_id' => SecureRandom.uuid,
                  'base_revision' => @revision, 'replace' => !!@replace,
                  'scale' => @scale, 'block' => @block, 'origin' => @origin,
                  'mode' => @mode || 'single', 'palette' => PALETTES.fetch(@palette || 'stable'),
                  'meshes' => meshes.select { |k, _| @replace || mesh_hashes[k] != @mesh_hashes[k] },
                  'mesh_colors' => meshes.select { |k, _| !@replace && mesh_hashes[k] == @mesh_hashes[k] && color_hashes[k] != (@color_hashes || {})[k] }.transform_values { |v| v['colors'] },
                  'instances' => instances.select { |k, _| @replace || instance_hashes[k] != @instance_hashes[k] },
                  'deleted' => @instance_hashes.keys - instance_hashes.keys }
      @pending = [payload, mesh_hashes, instance_hashes, color_hashes]
      send_pending
    end

    def send_pending
      pending = @pending
      report('正在计算和提交增量…')
      request('/v1/scene', pending[0]) do |data|
        @mesh_hashes = pending[1]; @instance_hashes = pending[2]; @color_hashes = pending[3]
        @revision = data['revision']; @pending = nil; @replace = false
        @color_matches = data['color_matches'] || []
        @palette_categories = data['palette_categories'] || []
        @candidate_count = data['candidate_count']
        report("模型已提交：目标 #{data['target_blocks']} 方块，待写入 #{data['pending']}，冲突 #{data['conflicts']}。")
      end
    end
  end

  unless file_loaded?(__FILE__)
    boot
    file_loaded(__FILE__)
  end
end
