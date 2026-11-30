'use client'

import { SystemCard } from './system-card'
import { systemCards } from './system-cards-data'

type SystemTypeFilter = 'all' | 'frontend' | 'midend' | 'backend'

interface SystemCardsProps {
  activeTab?: SystemTypeFilter
}

export function SystemCards({ activeTab = 'all' }: SystemCardsProps) {
  const filteredCards = activeTab === 'all'
    ? systemCards
    : systemCards.filter(card => card.systemTypeId === activeTab)

  return (
    <section className="py-6 bg-background">
      <div className="max-w-6xl mx-auto px-4">
        <h2 className="text-2xl font-bold text-foreground text-center mb-6">
          选择您的工作台
        </h2>

        <div className="grid grid-cols-1 md:grid-cols-3 lg:grid-cols-5 gap-6">
          {filteredCards.map((card) => (
            <SystemCard key={card.id} {...card} />
          ))}
        </div>
      </div>
    </section>
  )
}
