import { describe, it, expect } from 'vitest'
import { render, screen } from '@testing-library/react'
import { RoleSwitcher } from '../role-switcher'

describe('RoleSwitcher Component', () => {
  it('should render current user name', () => {
    render(<RoleSwitcher />)
    expect(screen.getByText('RFV')).toBeInTheDocument()
  })

  it('should render current user role', () => {
    render(<RoleSwitcher />)
    expect(screen.getByText('录审专员')).toBeInTheDocument()
  })
})
