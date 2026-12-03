# frozen_string_literal: true

module SU2MC
  module Incremental
    module_function

    def changes(meshes, instances, mesh_hashes, color_hashes, instance_hashes,
                previous_mesh_hashes, previous_color_hashes, previous_instance_hashes,
                replace:)
      if replace
        return [meshes, {}, instances, []]
      end

      changed_meshes = meshes.select do |key, _mesh|
        previous_mesh_hashes[key] != mesh_hashes[key]
      end
      changed_colors = meshes.each_with_object({}) do |(key, mesh), changes|
        next unless previous_mesh_hashes[key] == mesh_hashes[key]
        changes[key] = mesh['colors'] if previous_color_hashes[key] != color_hashes[key]
      end
      changed_instances = instances.select do |key, _instance|
        previous_instance_hashes[key] != instance_hashes[key]
      end
      [changed_meshes, changed_colors, changed_instances,
       previous_instance_hashes.keys - instance_hashes.keys]
    end
  end
end
