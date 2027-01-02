# Changelog

## [0.17.2](https://github.com/sc-boardgame/server/compare/v0.17.1...v0.17.2) (2027-01-02)


### Bug Fixes

* no special Build discount for workers ([#62](https://github.com/sc-boardgame/server/issues/62)) ([f1a6b71](https://github.com/sc-boardgame/server/commit/f1a6b71263b1d7eb98508f36aa83d6180a1a247e))

## [0.17.1](https://github.com/sc-boardgame/server/compare/v0.17.0...v0.17.1) (2027-01-02)


### Bug Fixes

* return a reinforcement card to hand when its skirmish is played from the deck ([#60](https://github.com/sc-boardgame/server/issues/60)) ([0c8e96f](https://github.com/sc-boardgame/server/commit/0c8e96f7ea96704db2a820dfd8af3e4ae6e3a804))

## [0.17.0](https://github.com/sc-boardgame/server/compare/v0.16.0...v0.17.0) (2027-01-02)


### Features

* support the option Faster Survival ([#57](https://github.com/sc-boardgame/server/issues/57)) ([dd89be3](https://github.com/sc-boardgame/server/commit/dd89be31da70541bdfa7d5486bf90d69d5fb7599))


### Bug Fixes

* follow the ambiguous rules PDF and the official FAQ in fifteen cases ([#58](https://github.com/sc-boardgame/server/issues/58)) ([679e03e](https://github.com/sc-boardgame/server/commit/679e03ebe980476e70a676b58d9960de5af018b8))
* keep splash damage when its card is recharged, and use the printed base-game Scourge ([#59](https://github.com/sc-boardgame/server/issues/59)) ([3c58357](https://github.com/sc-boardgame/server/commit/3c58357dde668133eeed625186722c490dbc7bd9))
* lift a base only after a unit has moved ([#55](https://github.com/sc-boardgame/server/issues/55)) ([1b7f60a](https://github.com/sc-boardgame/server/commit/1b7f60aeda1b9c99b790bdf42945a5662147f64b))

## [0.16.0](https://github.com/sc-boardgame/server/compare/v0.15.1...v0.16.0) (2027-01-02)


### Features

* send why a unit was destroyed ([#53](https://github.com/sc-boardgame/server/issues/53)) ([7dc9fe4](https://github.com/sc-boardgame/server/commit/7dc9fe4897d731d4374301d1e6c56ee8ebb0983c))


### Bug Fixes

* destroy own pieces only while executing an order, with units from Event cards replacing the same type ([#51](https://github.com/sc-boardgame/server/issues/51)) ([a081f43](https://github.com/sc-boardgame/server/commit/a081f439666fb173d4639923f04a02cf3671e90c))
* draw an Event card for an order that did nothing ([#54](https://github.com/sc-boardgame/server/issues/54)) ([6a002d4](https://github.com/sc-boardgame/server/commit/6a002d4c908dabe0572a995c51a3b94388efcdb9))

## [0.15.1](https://github.com/sc-boardgame/server/compare/v0.15.0...v0.15.1) (2027-01-01)


### Bug Fixes

* a revealed order can no longer be undone ([#49](https://github.com/sc-boardgame/server/issues/49)) ([bc0eac4](https://github.com/sc-boardgame/server/commit/bc0eac4d069ac57ea92d0c1618b8579bf026c26b))

## [0.15.0](https://github.com/sc-boardgame/server/compare/v0.14.0...v0.15.0) (2027-01-01)


### Features

* keep the chat across restarts and let idle games be suspended ([#47](https://github.com/sc-boardgame/server/issues/47)) ([5840e0d](https://github.com/sc-boardgame/server/commit/5840e0d2091c68b902763b8e51336246cddb15a1))

## [0.14.0](https://github.com/sc-boardgame/server/compare/v0.13.0...v0.14.0) (2027-01-01)


### Features

* tell the manager whom the game waits for ([#45](https://github.com/sc-boardgame/server/issues/45)) ([2ade8be](https://github.com/sc-boardgame/server/commit/2ade8be7154663293b22b507860190dba0d0f71f))

## [0.13.0](https://github.com/sc-boardgame/server/compare/v0.12.0...v0.13.0) (2027-01-01)


### Features

* let teams choose their factions ([#43](https://github.com/sc-boardgame/server/issues/43)) ([376d510](https://github.com/sc-boardgame/server/commit/376d510f5268811c896e425aa069074dfa8fe483))

## [0.12.0](https://github.com/sc-boardgame/server/compare/v0.11.1...v0.12.0) (2026-12-29)


### Features

* let AIs choose their factions last ([#41](https://github.com/sc-boardgame/server/issues/41)) ([8916e2d](https://github.com/sc-boardgame/server/commit/8916e2d5b2a6c83f41d03f8925f7d33079cdd15e))

## [0.11.1](https://github.com/sc-boardgame/server/compare/v0.11.0...v0.11.1) (2026-12-29)


### Bug Fixes

* **deps:** count every bonus in a skirmish's final attack and health ([#37](https://github.com/sc-boardgame/server/issues/37)) ([95c237d](https://github.com/sc-boardgame/server/commit/95c237d42b2abbe1d3c99b157579fa5ff1c8df8b))

## [0.11.0](https://github.com/sc-boardgame/server/compare/v0.10.0...v0.11.0) (2026-12-29)


### Features

* give AIs the same turn timer as players ([#33](https://github.com/sc-boardgame/server/issues/33)) ([077696e](https://github.com/sc-boardgame/server/commit/077696e69c615a83d4227ad041c2d0a5a080002e))

## [0.10.0](https://github.com/sc-boardgame/server/compare/v0.9.0...v0.10.0) (2026-12-29)


### Features

* let the attacker choose which excess units are lost ([#31](https://github.com/sc-boardgame/server/issues/31)) ([c8bf80d](https://github.com/sc-boardgame/server/commit/c8bf80d889210e438e32681fdade4b45c14f417c))

## [0.9.0](https://github.com/sc-boardgame/server/compare/v0.8.0...v0.9.0) (2026-12-28)


### Features

* let a player take back a card played from the deck in battle ([#28](https://github.com/sc-boardgame/server/issues/28)) ([6fb9321](https://github.com/sc-boardgame/server/commit/6fb9321803efe4c207e2a44c135ba81d50fe5f2d))
* let players undo moves in games with the undo rule ([#27](https://github.com/sc-boardgame/server/issues/27)) ([968ebb7](https://github.com/sc-boardgame/server/commit/968ebb7c11994a14730e79196ba932a8d530fd46))
* tell players when a cloaked unit had no room to withdraw ([#30](https://github.com/sc-boardgame/server/issues/30)) ([63f2617](https://github.com/sc-boardgame/server/commit/63f261765989c39d653624cd516509ba5f4d46fc))

## [0.8.0](https://github.com/sc-boardgame/server/compare/v0.7.2...v0.8.0) (2026-12-28)


### Features

* let an AI ask to give up, with its human opponents deciding ([#24](https://github.com/sc-boardgame/server/issues/24)) ([1d0c526](https://github.com/sc-boardgame/server/commit/1d0c526490ddd5bd351d096dd3a11ef5a2465500))


### Bug Fixes

* **deps:** hold the card slot until the Adaptive Strategy choice is made ([#25](https://github.com/sc-boardgame/server/issues/25)) ([6b07cf5](https://github.com/sc-boardgame/server/commit/6b07cf5feb2db395995bd210431d4e25b23adf44))

## [0.7.2](https://github.com/sc-boardgame/server/compare/v0.7.1...v0.7.2) (2026-12-28)


### Bug Fixes

* **deps:** let Rich Vein be played with fewer than two workers left ([#22](https://github.com/sc-boardgame/server/issues/22)) ([a0feee7](https://github.com/sc-boardgame/server/commit/a0feee779277b4a81f60b886f49ccccd7a556ab0))

## [0.7.1](https://github.com/sc-boardgame/server/compare/v0.7.0...v0.7.1) (2026-12-28)


### Bug Fixes

* **deps:** count only R&D modules toward the Special Order Pool limit ([#19](https://github.com/sc-boardgame/server/issues/19)) ([7508df3](https://github.com/sc-boardgame/server/commit/7508df3d9d0859538b53cf829d5752b4bb821131))
* follow the last message of the event stream with a comment ([#21](https://github.com/sc-boardgame/server/issues/21)) ([e04e2c5](https://github.com/sc-boardgame/server/commit/e04e2c50f1b4665cd6ccf0c52a6e44b908da10d5))

## [0.7.0](https://github.com/sc-boardgame/server/compare/v0.6.0...v0.7.0) (2026-12-28)


### Features

* let a player forfeit the game ([#17](https://github.com/sc-boardgame/server/issues/17)) ([513642a](https://github.com/sc-boardgame/server/commit/513642a6463f2447efc4095457f119506fedeb0d))

## [0.6.0](https://github.com/sc-boardgame/server/compare/v0.5.1...v0.6.0) (2026-12-28)


### Features

* game timer, turn timer with extensions, and a vote on absent players ([#13](https://github.com/sc-boardgame/server/issues/13)) ([f9ba5b4](https://github.com/sc-boardgame/server/commit/f9ba5b4a7ea06aecd9832d62d8b711633242f294))
* send players how many of their own orders are left ([#15](https://github.com/sc-boardgame/server/issues/15)) ([8375857](https://github.com/sc-boardgame/server/commit/837585725b237c3218f4327b90236ddae111623c))


### Bug Fixes

* **deps:** list two Event cards at once quickly on large maps ([#16](https://github.com/sc-boardgame/server/issues/16)) ([04b5648](https://github.com/sc-boardgame/server/commit/04b56489f686237cc6373d0148c0c3f2971711a5))

## [0.5.1](https://github.com/sc-boardgame/server/compare/v0.5.0...v0.5.1) (2026-12-28)


### Bug Fixes

* limits per seat and replaceable seat tokens ([#10](https://github.com/sc-boardgame/server/issues/10)) ([760a1e3](https://github.com/sc-boardgame/server/commit/760a1e3eec6db60b13b92e9dfd7d890525ad307a))

## [0.5.0](https://github.com/sc-boardgame/server/compare/v0.4.0...v0.5.0) (2026-12-27)


### Features

* in-game chat for players and AIs ([#7](https://github.com/sc-boardgame/server/issues/7)) ([4610205](https://github.com/sc-boardgame/server/commit/46102057d19a51849498e93235b92bb93d945ed3))
* let Jim Raynor's seat act for the Overmind in Trump Card ([#5](https://github.com/sc-boardgame/server/issues/5)) ([061fc22](https://github.com/sc-boardgame/server/commit/061fc2228f3cbe42de3046f4091505755bcf7fdc))
* record a finished game so that it can be watched again ([#8](https://github.com/sc-boardgame/server/issues/8)) ([9f61d7c](https://github.com/sc-boardgame/server/commit/9f61d7c89b475045709ba26330983a00c882c6b4))

## [0.4.0](https://github.com/sc-boardgame/server/compare/v0.3.22...v0.4.0) (2026-12-27)


### Features

* play with the optional rules and game modes ([#56](https://github.com/sc-boardgame/server/issues/56)) ([cda4a15](https://github.com/sc-boardgame/server/commit/cda4a15206baf753d3420b95df64ae875db6be07))
* run the engine's printed scenarios ([#57](https://github.com/sc-boardgame/server/issues/57)) ([405a233](https://github.com/sc-boardgame/server/commit/405a2334594c364db12e7633c925b516dfe892ed))


### Bug Fixes

* clear the SonarQube security findings ([#3](https://github.com/sc-boardgame/server/issues/3)) ([fc5c802](https://github.com/sc-boardgame/server/commit/fc5c8022d7de3fc1a21347f101e818034cfee83a))
* Event cards no longer stall Eye of the Storm ([#58](https://github.com/sc-boardgame/server/issues/58)) ([58392af](https://github.com/sc-boardgame/server/commit/58392af7adc2eb4babc1a31a0d3a1d289bcbb284))

## [0.3.22](https://github.com/sc-boardgame/server/compare/v0.3.21...v0.3.22) (2026-12-27)


### Bug Fixes

* **deps:** update the engine pin so AIs can choose Storage Facilities ([#54](https://github.com/sc-boardgame/server/issues/54)) ([ee6f694](https://github.com/sc-boardgame/server/commit/ee6f69474b5d965153f3a35b253b4cd688117004))

## [0.3.21](https://github.com/sc-boardgame/server/compare/v0.3.20...v0.3.21) (2026-12-26)


### Bug Fixes

* use Gradle 9.9.4 in the Gitea build ([#52](https://github.com/sc-boardgame/server/issues/52)) ([e11c2c8](https://github.com/sc-boardgame/server/commit/e11c2c81123c68f4044cea382bfe2ea156930ab6))

## [0.3.20](https://github.com/sc-boardgame/server/compare/v0.3.19...v0.3.20) (2026-12-26)


### Bug Fixes

* **deps:** update the engine pin and dependencies, build with Java 25 ([#50](https://github.com/sc-boardgame/server/issues/50)) ([fbaf5a8](https://github.com/sc-boardgame/server/commit/fbaf5a8e38a9c1cdcccd6a1c7f6c2c323f4015d3))

## [0.3.19](https://github.com/sc-boardgame/server/compare/v0.3.18...v0.3.19) (2026-12-26)


### Bug Fixes

* **deps:** update rulesEngine pin to 10025ed ([#29](https://github.com/sc-boardgame/server/issues/29)) ([74211cf](https://github.com/sc-boardgame/server/commit/74211cf531e1aac565b36e5fe307ba6a46385143))

## [0.3.18](https://github.com/sc-boardgame/server/compare/v0.3.17...v0.3.18) (2026-10-04)


### Bug Fixes

* **deps:** update rulesEngine pin to c97ca3f ([#27](https://github.com/sc-boardgame/server/issues/27)) ([0e5a14d](https://github.com/sc-boardgame/server/commit/0e5a14d8ad82e673d63f9a9d69ee4be018037cb9))

## [0.3.17](https://github.com/sc-boardgame/server/compare/v0.3.16...v0.3.17) (2026-10-03)


### Bug Fixes

* **deps:** update rulesEngine pin to 42a5e5d (Collateral Damage after all skirmishes) ([#25](https://github.com/sc-boardgame/server/issues/25)) ([5bb8731](https://github.com/sc-boardgame/server/commit/5bb87316edad57760fd2c1d7757ed49d5771fb31))

## [0.3.16](https://github.com/sc-boardgame/server/compare/v0.3.15...v0.3.16) (2026-10-03)


### Bug Fixes

* **deps:** update rulesEngine pin to 41fbf06 ([#23](https://github.com/sc-boardgame/server/issues/23)) ([c1a01c1](https://github.com/sc-boardgame/server/commit/c1a01c13282610427c324825ef5a326bc51427ec))

## [0.3.15](https://github.com/sc-boardgame/server/compare/v0.3.14...v0.3.15) (2026-10-03)


### Bug Fixes

* **ci:** make Renovate's pin commits conventional in every repo ([a377fa9](https://github.com/sc-boardgame/server/commit/a377fa97ea61789bf810c7a60727579932211418))
* support rulesEngine 401b8b1 (order-stack rotation, Stage III leadership, BW events) ([#21](https://github.com/sc-boardgame/server/issues/21)) ([cd0b650](https://github.com/sc-boardgame/server/commit/cd0b650bb8c881125e888ed747ab1aaad664b07f))
* support rulesEngine 6e614ce (Subtle Planning, Heroic Strategy, Fortified Position, Inspiring Leadership) ([#22](https://github.com/sc-boardgame/server/issues/22)) ([5e732ac](https://github.com/sc-boardgame/server/commit/5e732ac8267d74ab411b9eb6491f60e3a29b5242))
