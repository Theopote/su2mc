# frozen_string_literal: true

# E30-D4.2 D4-R13: mesh cache epoch + cached vs full-export equivalence (headless).

require 'digest'
require 'json'
require_relative '../su-plugin/su2mc/incremental'

def check(value, detail)
  raise detail unless value
end

# Synthetic mesh store mirroring production key + epoch semantics.
class MeshStore
  attr_reader :epoch, :cache, :metrics

  def initialize
    @epoch = 0
    @cache = {}
    @metrics = { built: 0, reused: 0 }
  end

  def bump!(key = nil)
    @epoch += 1
    if key
      @cache.delete(key)
    else
      @cache.clear
    end
  end

  def collect(key, verts, tris, colors, force_full: false)
    if !force_full && (cached = @cache[key]) && cached[:epoch] == @epoch
      @metrics[:reused] += 1
      return cached[:mesh]
    end
    mesh = { 'vertices' => verts, 'triangles' => tris, 'colors' => colors }
    @cache[key] = { mesh: mesh, epoch: @epoch } unless force_full
    @metrics[:built] += 1
    mesh
  end
end

store = MeshStore.new
mesh_a = store.collect('definition-1', [[0, 0, 0]], [[0, 0, 0]], [nil])
mesh_a2 = store.collect('definition-1', [[9, 9, 9]], [[0, 0, 0]], [nil]) # should reuse
check(mesh_a.equal?(mesh_a2), 'same epoch must reuse mesh object')
check(store.metrics[:reused] == 1 && store.metrics[:built] == 1, "reuse metrics=#{store.metrics}")

# Instance move: do not bump definition mesh key → still reuse.
mesh_a3 = store.collect('definition-1', [[1, 1, 1]], [[0, 0, 0]], [nil])
check(mesh_a3.equal?(mesh_a), 'instance move must not rebuild mesh')

# Definition edit invalidates key.
store.bump!('definition-1')
mesh_b = store.collect('definition-1', [[2, 2, 2]], [[0, 0, 0]], ['red'])
check(!mesh_b.equal?(mesh_a), 'after invalidate must rebuild')
check(mesh_b['vertices'] == [[2, 2, 2]], 'rebuilt verts')

# Force-full bypass must match cached geometry hashes after rebuild.
store2 = MeshStore.new
cached = store2.collect('definition-2', [[0, 1, 0], [1, 1, 0], [0, 0, 0]], [[0, 1, 2]], [nil])
full = store2.collect('definition-2', [[0, 1, 0], [1, 1, 0], [0, 0, 0]], [[0, 1, 2]], [nil], force_full: true)
check(cached == full, 'force-full must equal cached content')
check(store2.metrics[:built] == 2, 'force-full still counts as built')

# Incremental: instance-only change must not emit mesh geometry patch.
meshes = { 'd1' => cached }
instances_a = { 'p/1' => { 'mesh_id' => 'd1', 'transform' => [1] * 16, 'color' => nil } }
instances_b = { 'p/1' => { 'mesh_id' => 'd1', 'transform' => [2] * 16, 'color' => nil } }
mh = { 'd1' => Digest::SHA256.hexdigest(JSON.generate(cached.reject { |k, _| k == 'colors' })) }
ch = { 'd1' => Digest::SHA256.hexdigest(JSON.generate(cached['colors'])) }
ih_a = instances_a.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
ih_b = instances_b.transform_values { |v| Digest::SHA256.hexdigest(JSON.generate(v)) }
geo, colors, inst, deleted = SU2MC::Incremental.changes(
  meshes, instances_b, mh, ch, ih_b, mh, ch, ih_a, replace: false
)
check(geo.empty?, 'instance move must not emit geometry')
check(colors.empty?, 'instance move must not emit colors')
check(!inst.empty?, 'instance move must emit instance patch')
check(deleted.empty?, 'instance move must not delete')

puts 'ruby_mesh_cache_test: ok'
