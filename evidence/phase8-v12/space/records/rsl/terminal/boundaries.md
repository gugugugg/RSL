# A01 分区边界

坐标为蓝图中的闭区间整数格。运行边界另计声明通行区、操作净空与已知机械行程。

| 工程 | 分区 | 维度 | 锚点 | 初始最小格 | 初始最大格 | 运行最小格 | 运行最大格 |
|---|---|---|---|---|---|---|---|
| fixture | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,1,0 | 0,0,0 | 0,1,0 |
| idpass | main | minecraft:overworld | 0,0,0 | 1,0,0 | 1,0,0 | 1,0,0 | 1,0,0 |
| idpair | main | minecraft:overworld | 0,0,0 | 1,0,0 | 2,0,0 | 1,0,0 | 2,0,0 |
| idwrap | main | minecraft:overworld | 0,0,0 | -3,0,0 | -3,1,0 | -3,0,0 | -3,1,0 |
| selectanchor | main | minecraft:overworld | 0,0,0 | -4,1,0 | 3,1,0 | -4,1,0 | 3,1,0 |
| negbox | main | minecraft:overworld | 0,0,0 | -1,-1,-1 | 3,-1,-1 | -1,-1,-1 | 3,-1,-1 |
| combined | main | minecraft:overworld | 0,0,0 | 0,0,0 | 6,1,0 | 0,0,0 | 6,1,0 |
| rootmotion | main | minecraft:overworld | 0,0,0 | 0,0,0 | 2,0,0 | 0,0,0 | 2,0,0 |
| solverload | main | minecraft:overworld | 0,0,0 | 0,0,-1 | 2,0,0 | 0,0,-1 | 2,0,0 |
| worldmat | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| refill | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| slatx | main | minecraft:overworld | 0,0,0 | -5,0,-2 | -4,0,-2 | -5,0,-2 | -4,0,-2 |
| slatz | main | minecraft:overworld | 0,0,0 | -5,0,-3 | -5,0,-2 | -5,0,-3 | -5,0,-2 |
| neutral | lower | minecraft:the_nether | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| extra | west | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| extra | east | minecraft:the_nether | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| extra | main | minecraft:overworld | 0,0,0 | -1,0,0 | -1,0,0 | -1,0,0 | -1,0,0 |
| padding | main | minecraft:overworld | 0,0,0 | -1,0,-1 | 1,0,1 | -1,0,-1 | 1,0,1 |
| nether | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| bindok | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| reopen | lower | minecraft:the_nether | 1,0,1 | -6,0,0 | -2,1,2 | -6,0,0 | -2,1,2 |
| world | main | minecraft:overworld | 2,1,3 | -4,0,2 | -1,0,2 | -4,0,2 | -1,0,2 |
| worldops | main | minecraft:overworld | 2,1,3 | -4,0,2 | -1,0,2 | -4,0,2 | -1,0,2 |
| worldmulti | east | minecraft:overworld | 3,1,2 | 4,1,2 | 4,2,2 | 4,1,2 | 4,2,2 |
| worldmulti | south | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| worldmulti | west | minecraft:overworld | 3,1,2 | 4,1,2 | 4,2,2 | 4,1,2 | 4,2,2 |
| worldmulti | north | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| unknown | main | minecraft:overworld | 0,0,0 | -3,2,1 | -3,2,1 | -3,2,1 | -3,2,1 |
| earlyload | main | minecraft:overworld | 0,0,0 | -5,1,0 | -5,1,0 | -5,1,0 | -5,1,0 |
| itercart | main | minecraft:overworld | 0,0,0 | -1,0,-1 | 6,0,0 | -1,0,-1 | 6,0,0 |
| aliascart | main | minecraft:overworld | 0,0,0 | -1,0,-1 | -1,0,0 | -1,0,-1 | -1,0,0 |
| autoanchor | main | minecraft:overworld | 0,0,0 | -9,1,0 | -9,1,0 | -9,1,0 | -9,1,0 |
| six | main | minecraft:overworld | 0,0,0 | 0,0,0 | 3,1,2 | 0,0,0 | 3,1,2 |
| turn | main | minecraft:overworld | 7,-4,0 | -2,-1,-18 | 5,1,-12 | -2,-1,-18 | 5,1,-12 |
| axis | main | minecraft:overworld | 0,0,0 | 1,2,3 | 1,2,3 | 1,2,3 | 1,2,3 |
| region | main | minecraft:overworld | 0,0,0 | -3,0,0 | 3,2,0 | -3,0,0 | 3,2,0 |
| hole | main | minecraft:overworld | 0,0,0 | -1,0,0 | 1,0,0 | -1,0,0 | 1,0,0 |
| lateral | main | minecraft:overworld | 0,0,0 | -7,0,5 | -7,1,5 | -7,0,5 | -7,1,5 |
| recoverpose | main | minecraft:overworld | 0,0,0 | -10,0,5 | -7,1,5 | -10,0,5 | -7,1,5 |
| patchpose | main | minecraft:overworld | 0,0,0 | 3,0,-9 | 3,1,-9 | 3,0,-9 | 3,1,-9 |
| patchsolver | main | minecraft:overworld | 0,0,0 | 0,0,-9 | 3,1,-9 | 0,0,-9 | 3,1,-9 |
| recoverbase | main | minecraft:overworld | 0,0,0 | -7,0,5 | -4,1,5 | -7,0,5 | -4,1,5 |
| recoverfixed | main | minecraft:overworld | 0,0,0 | -7,0,0 | 3,1,5 | -7,0,0 | 3,1,5 |
| recoveraxis | main | minecraft:overworld | 0,0,0 | -7,0,5 | -7,1,5 | -7,0,5 | -7,1,5 |
| recoverchoice | main | minecraft:overworld | 0,0,0 | -7,0,5 | -7,1,5 | -7,0,5 | -7,1,5 |
| header | main | minecraft:overworld | 0,0,0 | -11,2,-7 | 12,4,11 | -11,2,-7 | 12,4,11 |
| sharedfree | main | minecraft:overworld | 0,0,0 | -1,0,0 | 3,0,0 | -1,0,0 | 3,0,0 |
| replacefree | main | minecraft:overworld | 0,0,0 | -1,0,0 | 3,0,0 | -1,0,0 | 3,0,0 |
| airfree | main | minecraft:overworld | 0,0,0 | -1,0,0 | 3,0,0 | -1,0,0 | 3,0,0 |
| movesearch | main | minecraft:overworld | 0,0,0 | -1,0,0 | 3,0,0 | -1,0,0 | 3,0,0 |
| motorfree | main | minecraft:overworld | 0,0,0 | 0,0,0 | 5,0,0 | 0,0,0 | 5,0,0 |
| sharedreserved | main | minecraft:overworld | 0,0,0 | -1,0,0 | 3,0,0 | -1,0,0 | 3,0,0 |
| late | main | minecraft:overworld | 0,0,0 | -7,0,5 | -7,1,5 | -7,0,5 | -7,1,5 |
| pairport | main | minecraft:overworld | 0,0,0 | 0,0,-1 | 0,1,1 | 0,0,-1 | 0,1,1 |
| samecontact | main | minecraft:overworld | 0,0,0 | 0,0,-1 | 0,1,-1 | 0,0,-1 | 0,1,-1 |
| retained | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| bundled | east | minecraft:overworld | 1,1,1 | 0,0,0 | 3,4,2 | 0,0,0 | 3,4,2 |
| bundled | south | minecraft:the_nether | 2,1,1 | 0,0,0 | 3,4,2 | 0,0,0 | 3,4,2 |
| bundled | west | minecraft:overworld | 1,1,1 | 0,0,0 | 3,4,2 | 0,0,0 | 3,4,2 |
| bundled | north | minecraft:the_nether | 2,1,1 | 0,0,0 | 3,4,2 | 0,0,0 | 3,4,2 |
| group | main | minecraft:overworld | 0,0,0 | 11,64,13 | 11,66,22 | 11,64,13 | 11,66,22 |
| typed | main | minecraft:overworld | 0,0,0 | -2,0,-1 | -2,0,2 | -2,0,-1 | -2,0,2 |
| patches | main | minecraft:overworld | 0,0,0 | -4,0,0 | 1,1,0 | -4,0,0 | 1,1,0 |
| merged | main | minecraft:overworld | 0,0,0 | -5,1,0 | -5,1,0 | -5,1,0 | -5,1,0 |
| shared | main | minecraft:overworld | 0,0,0 | -1,0,0 | 1,0,0 | -1,0,0 | 1,0,0 |
| replacement | main | minecraft:overworld | 0,0,0 | -1,0,0 | 1,0,0 | -1,0,0 | 1,0,0 |
| bound | main | minecraft:overworld | 0,0,0 | -7,0,-2 | -7,1,2 | -7,0,-2 | -7,1,2 |
| cargo | main | minecraft:overworld | 0,0,0 | -4,0,2 | 11,1,7 | -4,0,2 | 11,1,7 |
| tailcart | main | minecraft:overworld | 0,0,0 | -4,0,2 | 11,1,7 | -4,0,2 | 11,1,7 |
| dosing | main | minecraft:overworld | 0,0,0 | -5,0,0 | -5,0,0 | -5,0,0 | -5,0,0 |
| wagon | main | minecraft:overworld | 0,0,0 | -1,0,-1 | -1,1,0 | -1,0,-1 | -1,1,0 |
| halfopen | main | minecraft:overworld | 0,0,0 | -1,-1,-1 | -1,-1,-1 | -1,-1,-1 | -1,-1,-1 |
| motionpath | main | minecraft:overworld | 0,0,0 | -1,0,1 | -1,0,1 | -4,0,1 | -1,2,1 |
| motor | main | minecraft:overworld | 0,0,0 | 0,0,0 | 2,0,0 | 0,0,0 | 2,0,0 |
| mover | main | minecraft:overworld | 0,0,0 | 0,0,0 | 1,0,0 | 0,0,0 | 1,0,0 |
| four | east | minecraft:overworld | 3,1,2 | 4,1,2 | 4,2,2 | 4,1,2 | 4,2,2 |
| four | south | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| four | west | minecraft:overworld | 3,1,2 | 4,1,2 | 4,2,2 | 4,1,2 | 4,2,2 |
| four | north | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| mapped | hub | minecraft:overworld | -10,1,0 | -7,2,-1 | 14,3,0 | -7,2,-1 | 14,3,0 |
| mapped | south | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| mapped | north | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| mappednet | south | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| mappednet | north | minecraft:the_nether | 0,0,0 | -1,0,1 | -1,0,1 | -1,0,1 | -1,0,1 |
| mappednet | hub | minecraft:overworld | -10,1,0 | -6,2,0 | 4,3,0 | -6,2,0 | 4,3,0 |
| cascade16 | main | minecraft:overworld | 0,0,0 | 0,0,0 | 15,1,0 | 0,0,0 | 15,1,0 |
| exposed | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,1,0 | 0,0,0 | 0,1,0 |
| upright | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,1,0 | 0,0,0 | 0,1,0 |
| map | west | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| map | east | minecraft:the_nether | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| policy | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| impl | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| hold | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |
| relocate | main | minecraft:overworld | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 | 0,0,0 |

## 负例定位

| 工程 | 阶段 | 诊断 | 行 | 列 |
|---|---|---|---:|---:|
| idforget | structure | UNPLACED | 8 | 19 |
| idrepeat | structure | ALREADY_PLACED | 10 | 5 |
| idmachine | structure | MACHINE_REUSE | 4 | 21 |
| sizeempty | structure | NO_PHYSICAL_SIZE | 4 | 21 |
| reserved | structure | CONFLICT | 5 | 5 |
| unkauto | structure | SHAPE | 3 | 18 |
| combodust | layout | NO_SOLUTION | 18 | 1 |
| implicit | frontend | OPERATOR | 5 | 11 |
| oldmatch | structure | ATTACHED_INVENTORY | 6 | 5 |
| reserveattach | structure | ATTACHED_BINDING | 7 | 5 |
| slotcollision | layout | ENTITY_COLLISION | 13 | 5 |
| host | structure | PART_DIMENSION | 7 | 31 |
| ground | layout | PART_DIMENSION | 5 | 27 |
| mainclash | structure | DUPLICATE_PART | 12 | 5 |
| fixture:Shelf | physical | SUPPORT | 8 | 19 |
| fixture:Loose | physical | SUPPORT | 8 | 19 |
| fixture:test/MissingInside | physical | SUPPORT_FACE | 20 | 5 |
| fixture:test/WrongDirection | physical | SUPPORT_FACE | 24 | 5 |
| fixture:test/AsMachine | structure | SUPPORT_FACE | 35 | 5 |
| joinclash | structure | CONFLICT | 36 | 5 |
| narrow | structure | SHAPE | 4 | 5 |
| wrongworld | layout | PART_DIMENSION | 7 | 9 |
| bindremove | structure | ATTACHED_BINDING | 6 | 5 |
| readonlybox | frontend | READONLY | 7 | 15 |
| fixedhinge | layout | NO_SOLUTION | 4 | 1 |
| worldbad | frontend | PHASE | 5 | 12 |
| worldspan:test/Invalid | frontend | WORLD_POSITION | 11 | 22 |
| attached | structure | ATTACHED_BINDING | 13 | 5 |
| oldalias | structure | UNKNOWN_OR_PRIVATE | 12 | 15 |
| oldparent | structure | OWNERSHIP | 12 | 5 |
| oldprivate | frontend | UNKNOWN_OR_PRIVATE | 12 | 15 |
| colanchor | structure | DEFAULT_ANCHOR | 4 | 5 |
| dbanchor | structure | MULTIPLE_DEFAULT_ANCHORS | 5 | 5 |
| repanchor | frontend | DUPLICATE | 5 | 5 |
| negative | structure | ORIENTATION | 4 | 21 |
| zero | structure | SOURCE_ERROR | 3 | 28 |
| badstep | structure | SOURCE_ERROR | 4 | 18 |
| badpos | frontend | OPERATOR | 8 | 22 |
| gate | layout | NO_SOLUTION | 4 | 1 |
| fixedgate | layout | NO_SOLUTION | 4 | 1 |
| cycle | structure | RECURSION | 3 | 24 |
| foreign | structure | OWNERSHIP | 6 | 5 |
| readarea | frontend | READONLY | 7 | 15 |
| early | frontend | EARLY_SIZE | 9 | 18 |
| repeat | structure | CONFLICT | 6 | 5 |
| airvs | structure | CONFLICT | 6 | 5 |
| barrelshares | structure | UNSHAREABLE | 9 | 5 |
| cover | structure | ATTACHED_INVENTORY | 7 | 5 |
| boundclear | structure | ATTACHED_INVENTORY | 7 | 5 |
| batchturn | structure | ATTACHED_INVENTORY | 10 | 5 |
| notshared | layout | NO_SOLUTION | 10 | 1 |
| badshared | layout | UNSHAREABLE | 13 | 5 |
| replaceheld | layout | ATTACHED_BINDING | 18 | 5 |
| motordeny | layout | NO_SOLUTION | 9 | 1 |
| coincident | structure | CONFLICT | 9 | 5 |
| duplicate | structure | DUPLICATE_SLOT | 14 | 9 |
| badcount | structure | INVENTORY_RANGE | 5 | 5 |
| badcapacity | structure | INVENTORY_RANGE | 13 | 9 |
| badtype | structure | INVENTORY_RANGE | 7 | 9 |
| naked | structure | ENTITY_ITEM | 16 | 5 |
| marked | structure | SHAPE | 3 | 21 |
| fluidbad | structure | RESOURCE | 3 | 53 |
| biomebad | structure | RESOURCE | 3 | 88 |
| blockbad | structure | RESOURCE | 3 | 68 |
| wrongkind | frontend | RESOURCE | 3 | 49 |
| overrun | structure | MOTION_BOUNDS | 3 | 1 |
| dust | layout | MOTION_CONFLICT | 4 | 25 |
| cartwall | layout | ENTITY_COLLISION | 4 | 5 |
| blocked | layout | MOTION_CONFLICT | 4 | 5 |
| clearance | layout | CLEARANCE | 4 | 5 |
| motornone | layout | MOTION_CONFLICT | 4 | 25 |
| motorfalse | structure | SHARING_GUARD | 9 | 60 |
| motorguard | structure | SHARING_GUARD | 10 | 62 |
| bedbad | physical | PARTNER | 6 | 25 |
| doorbad | physical | PARTNER | 16 | 25 |
| pistonbad | physical | PARTNER | 11 | 25 |
| chestbad | physical | PARTNER | 13 | 25 |
| railbad | physical | SUPPORT | 8 | 25 |
| supportbad | physical | SUPPORT | 5 | 19 |
| partnet | structure | CROSS_PART | 43 | 5 |
| dimension | structure | PART_DIMENSION | 33 | 9 |
| unmapped | structure | PART_MAPPING | 32 | 5 |
| repeated | frontend | DUPLICATE | 35 | 9 |
| namecollision | frontend | DUPLICATE | 38 | 16 |
| privatepart | structure | PART_REQUIRED | 5 | 5 |
| cascade | structure | BOUNDS | 25 | 1 |
| private | layout | PRIVATE | 9 | 5 |
| face | physical | ORIENTATION | 15 | 5 |
| holder | structure | ATTACHED_INVENTORY | 7 | 5 |
| used | structure | PART_MAPPING | 8 | 5 |
| lateral:Holder | physical | ORIENTATION | 8 | 5 |
| recoverpose:Holder | layout | NO_SOLUTION | 10 | 1 |
| patchpose:Frame | physical | ORIENTATION | 8 | 5 |
| patchsolver:Frame | layout | NO_SOLUTION | 8 | 1 |
| recoverpose:Unturned | physical | ORIENTATION | 17 | 20 |
| recoverbase:Holder | layout | NO_SOLUTION | 6 | 1 |
| recoverbase:Unbraced | physical | SUPPORT | 7 | 19 |
