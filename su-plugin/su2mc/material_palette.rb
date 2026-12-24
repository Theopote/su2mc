# frozen_string_literal: true

require 'json'
require 'fileutils'

module SU2MC
  # Stable swatch loading, SketchUp Materials library installation, and
  # material-to-block/RGBA color sampling. Extended onto SU2MC so existing
  # call sites and harnesses keep working unchanged.
  module MaterialPalette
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
  end
end
