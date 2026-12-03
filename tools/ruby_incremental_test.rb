# frozen_string_literal: true
require_relative '../su-plugin/su2mc/incremental'

def check(value, detail)
  raise detail unless value
end

meshes = {
  'same' => { 'colors' => [[1, 2, 3]] },
  'geometry' => { 'colors' => [[4, 5, 6]] },
  'color' => { 'colors' => [[7, 8, 9]] }
}
instances = {
  'same' => { 'mesh_id' => 'same' },
  'changed' => { 'mesh_id' => 'color' }
}
result = SU2MC::Incremental.changes(
  meshes,
  instances,
  { 'same' => 'g0', 'geometry' => 'g2', 'color' => 'g0' },
  { 'same' => 'c0', 'geometry' => 'c0', 'color' => 'c1' },
  { 'same' => 'i0', 'changed' => 'i2' },
  { 'same' => 'g0', 'geometry' => 'g1', 'color' => 'g0', 'deleted-mesh' => 'gx' },
  { 'same' => 'c0', 'geometry' => 'c0', 'color' => 'c0' },
  { 'same' => 'i0', 'changed' => 'i1', 'deleted' => 'i3' },
  replace: false
)
check(result[0].keys == ['geometry'], 'geometry mesh filter failed')
check(result[1] == { 'color' => [[7, 8, 9]] }, 'color patch filter failed')
check(result[2].keys == ['changed'], 'instance filter failed')
check(result[3] == ['deleted'], 'deleted instance filter failed')

replacement = SU2MC::Incremental.changes(
  meshes, instances, {}, {}, {}, {}, {}, {}, replace: true
)
check(replacement[0] == meshes && replacement[2] == instances, 'replace snapshot failed')
check(replacement[1].empty? && replacement[3].empty?, 'replace included incremental fields')
puts 'Ruby incremental payload checks passed'
