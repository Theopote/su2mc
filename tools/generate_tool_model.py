"""Code-native locator item: a handle and red/green/blue coordinate arms."""
import json
from pathlib import Path

root=Path(__file__).resolve().parents[1]
def box(start,end,texture):
    return {"from":start,"to":end,"faces":{d:{"texture":"#"+texture} for d in ['north','south','east','west','up','down']}}

model={
    "parent":"minecraft:block/block",
    "textures":{"particle":"minecraft:block/iron_block","handle":"minecraft:block/deepslate_tiles",
                "hub":"minecraft:block/iron_block","x":"minecraft:block/redstone_block",
                "y":"minecraft:block/emerald_block","z":"minecraft:block/lapis_block"},
    "elements":[box([7,0,7],[9,9,9],"handle"),box([6,8,6],[10,12,10],"hub"),
                box([10,9,7],[16,11,9],"x"),box([7,12,7],[9,16,9],"y"),box([7,9,0],[9,11,6],"z")],
    "display":{
        "gui":{"rotation":[25,225,0],"translation":[0,0,0],"scale":[0.9,0.9,0.9]},
        "ground":{"rotation":[0,0,0],"translation":[0,3,0],"scale":[0.5,0.5,0.5]},
        "firstperson_righthand":{"rotation":[0,-90,25],"translation":[1,2,1],"scale":[0.7,0.7,0.7]},
        "firstperson_lefthand":{"rotation":[0,90,-25],"translation":[1,2,1],"scale":[0.7,0.7,0.7]},
        "thirdperson_righthand":{"rotation":[0,90,0],"translation":[0,3,1],"scale":[0.65,0.65,0.65]},
        "thirdperson_lefthand":{"rotation":[0,-90,0],"translation":[0,3,1],"scale":[0.65,0.65,0.65]}
    }
}
path=root/'mc-mod/src/main/resources/assets/su2mc/models/item/sync_tool.json'
path.parent.mkdir(parents=True,exist_ok=True)
path.write_text(json.dumps(model,indent=2)+'\n',encoding='utf-8')
print(path)
