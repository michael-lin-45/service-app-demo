import { useState, useEffect } from 'react'
import { generateSessionId } from '../hooks/useSession'
import { useI18n } from '../lib/i18n'

interface SessionDialogProps {
  open: boolean
  currentSessionId: string
  onClose: () => void
  onConfirm: (newId: string) => void
}

export function SessionDialog({ open, currentSessionId, onClose, onConfirm }: SessionDialogProps) {
  const { t } = useI18n()
  const [value, setValue] = useState(currentSessionId)

  useEffect(() => {
    if (open) setValue(currentSessionId)
  }, [open, currentSessionId])

  if (!open) return null

  return (
    <div
      className="absolute inset-0 z-[100] flex items-center justify-center bg-black/40 backdrop-blur-sm animate-fade-in"
      onClick={onClose}
    >
      <div
        className="bg-white rounded-3xl w-[320px] p-5 shadow-2xl animate-slide-up"
        onClick={(e) => e.stopPropagation()}
      >
        <div className="text-xl font-semibold text-harmony-text mb-1">{t('session.title')}</div>
        <div className="text-base text-harmony-text-secondary mb-4">
          {t('session.body')}
        </div>
        <input
          type="text"
          value={value}
          onChange={(e) => setValue(e.target.value)}
          placeholder={t('session.placeholder')}
          className="w-full px-3 py-2.5 bg-harmony-bg rounded-xl text-lg text-harmony-text placeholder-harmony-text-tertiary outline-none focus:ring-2 focus:ring-harmony-primary/30 font-mono"
          autoFocus
          onKeyDown={(e) => {
            if (e.key === 'Enter' && value.trim()) {
              onConfirm(value.trim())
            }
          }}
        />
        <div className="mt-3 flex items-center gap-2 text-[15px] text-harmony-text-tertiary">
          <span>{t('session.hint')}</span>
          <button
            onClick={() => setValue('100888')}
            className="px-2 py-0.5 rounded bg-harmony-bg hover:bg-harmony-primary/10 hover:text-harmony-primary transition-colors font-mono"
          >
            100888
          </button>
          <button
            onClick={() => setValue(generateSessionId())}
            className="px-2 py-0.5 rounded bg-harmony-bg hover:bg-harmony-primary/10 hover:text-harmony-primary transition-colors font-mono"
          >
            {t('session.random')}
          </button>
        </div>
        <div className="mt-5 flex gap-2">
          <button
            onClick={onClose}
            className="flex-1 py-2.5 text-lg text-harmony-text-secondary rounded-xl hover:bg-harmony-bg transition-colors"
          >
            {t('session.cancel')}
          </button>
          <button
            onClick={() => value.trim() && onConfirm(value.trim())}
            className="flex-1 py-2.5 text-lg text-white bg-harmony-primary rounded-xl hover:bg-harmony-primary-dark transition-colors font-medium"
          >
            {t('session.ok')}
          </button>
        </div>
      </div>
    </div>
  )
}
