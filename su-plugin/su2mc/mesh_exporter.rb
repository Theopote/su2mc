# frozen_string_literal: true

module SU2MC
  # SketchUp geometry traversal, face/definition mesh collection, and cached
  # mesh recoloring. Extended onto SU2MC so existing call sites stay intact.
  module MeshExporter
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
  end
end
