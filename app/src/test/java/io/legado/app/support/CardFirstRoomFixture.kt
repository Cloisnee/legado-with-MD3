package io.legado.app.support

import io.legado.app.data.AppDatabase
import io.legado.app.data.repository.*

class CardFirstRoomFixture(val db: AppDatabase) {
    val gate = RaBuildGenerationGate()
    val cards = CharacterCardRepository(db, db.characterCardDao, db.chapterCardDao)
    val chapters = ChapterCardRepository(db, db.characterCardDao, db.chapterCardDao,
        db.raBuildDao, db.raDirectionDao, db.raPlanADao, cards, gate)
    val builds = RaBuildRepository(db.raBuildDao, db.chapterCardDao, chapters, gate)
}
