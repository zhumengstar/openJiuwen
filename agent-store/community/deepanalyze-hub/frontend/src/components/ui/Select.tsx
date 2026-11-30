// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import React, {
  useState,
  useCallback,
  useRef,
  useEffect,
  useId,
} from 'react';
import { createPortal } from 'react-dom';
import { ChevronDown, Search, X } from 'lucide-react';
import { cn } from '../../utils/cn';
import { Input } from './Input';

interface SelectOption {
  value: string;
  label: string;
}

interface SelectProps {
  value?: string;
  onChange: (value: string) => void;
  options: SelectOption[];
  placeholder?: string;
  searchable?: boolean;
  disabled?: boolean;
  className?: string;
  style?: React.CSSProperties;
  'aria-label'?: string;
}

export function Select({
  value,
  onChange,
  options,
  placeholder = 'Select...',
  searchable = false,
  disabled = false,
  className,
  style,
  'aria-label': ariaLabel,
}: SelectProps) {
  const [isOpen, setIsOpen] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [dropdownPos, setDropdownPos] = useState<{ top: number; left: number; width: number } | null>(null);
  const containerRef = useRef<HTMLDivElement>(null);
  const triggerRef = useRef<HTMLButtonElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);
  const listboxId = useId();
  const buttonId = useId();

  const selectedOption = options.find((opt) => opt.value === value);

  const filteredOptions =
    searchable && searchQuery
      ? options.filter((opt) =>
          opt.label.toLowerCase().includes(searchQuery.toLowerCase())
        )
      : options;

  // Calculate dropdown position from trigger's viewport coordinates.
  // Uses position: fixed so NO ancestor overflow:hidden can clip the dropdown.
  const updateDropdownPos = useCallback(() => {
    const rect = triggerRef.current?.getBoundingClientRect();
    if (rect) {
      // Clamp to viewport — don't let dropdown extend below screen
      const maxTop = window.innerHeight - 320; // 320 ≈ dropdown maxHeight + padding
      setDropdownPos({
        top: Math.min(rect.bottom + 4, maxTop > 0 ? maxTop : rect.bottom + 4),
        left: rect.left,
        width: rect.width,
      });
    }
  }, []);

  const handleToggle = useCallback(() => {
    if (disabled) return;
    if (!isOpen) {
      updateDropdownPos();
      setSearchQuery('');
    }
    setIsOpen((prev) => !prev);
  }, [disabled, isOpen, updateDropdownPos]);

  const handleSelect = useCallback(
    (optionValue: string) => {
      onChange(optionValue);
      setIsOpen(false);
      setSearchQuery('');
    },
    [onChange]
  );

  // Click-outside detection (works with Portal since we check both refs)
  const handleClickOutside = useCallback((e: MouseEvent) => {
    const target = e.target as Node;
    if (
      containerRef.current &&
      !containerRef.current.contains(target) &&
      !document.getElementById(listboxId)?.contains(target)
    ) {
      setIsOpen(false);
      setSearchQuery('');
    }
  }, [listboxId]);

  useEffect(() => {
    if (isOpen) {
      document.addEventListener('mousedown', handleClickOutside);
      // Close on scroll/resize to avoid stale position
      const handleScroll = () => {
        updateDropdownPos();
      };
      const handleResize = () => {
        updateDropdownPos();
      };
      window.addEventListener('scroll', handleScroll, true);
      window.addEventListener('resize', handleResize);
      if (searchable && searchInputRef.current) {
        requestAnimationFrame(() => {
          searchInputRef.current?.focus();
        });
      }
      return () => {
        document.removeEventListener('mousedown', handleClickOutside);
        window.removeEventListener('scroll', handleScroll, true);
        window.removeEventListener('resize', handleResize);
      };
    }
  }, [isOpen, searchable, handleClickOutside, updateDropdownPos]);

  const handleKeyDown = useCallback(
    (e: React.KeyboardEvent) => {
      if (e.key === 'Escape') {
        setIsOpen(false);
        setSearchQuery('');
      } else if (e.key === 'Enter' && !isOpen) {
        handleToggle();
      }
    },
    [isOpen, handleToggle]
  );

  const containerStyle: React.CSSProperties = {
    position: 'relative',
    display: 'inline-flex',
    flexDirection: 'column',
    minWidth: 160,
    ...style,
  };

  const triggerStyle: React.CSSProperties = {
    display: 'flex',
    alignItems: 'center',
    justifyContent: 'space-between',
    height: 36,
    padding: '0 var(--space-3)',
    background: 'var(--bg-primary)',
    border: `1px solid ${isOpen ? 'var(--border-focus)' : 'var(--border-primary)'}`,
    borderRadius: 'var(--radius-md)',
    color: selectedOption ? 'var(--text-primary)' : 'var(--text-tertiary)',
    fontSize: 'var(--text-sm)',
    fontFamily: 'var(--font-sans)',
    cursor: disabled ? 'not-allowed' : 'pointer',
    opacity: disabled ? 0.5 : 1,
    transition:
      'border-color var(--transition-fast), box-shadow var(--transition-fast)',
    outline: 'none',
    boxShadow: isOpen ? '0 0 0 3px var(--brand-light)' : 'none',
    width: '100%',
  };

  // Dropdown rendered via Portal — position:fixed makes it immune to
  // ancestor overflow:hidden clipping (#20).
  const dropdownContent = isOpen && dropdownPos ? (
    <div
      id={listboxId}
      role="listbox"
      aria-labelledby={buttonId}
      style={{
        position: 'fixed',
        top: dropdownPos.top,
        left: dropdownPos.left,
        width: dropdownPos.width,
        background: 'var(--surface-primary)',
        border: '1px solid var(--border-primary)',
        borderRadius: 'var(--radius-lg)',
        boxShadow: 'var(--shadow-lg)',
        zIndex: 99999,
        display: 'flex',
        flexDirection: 'column',
        maxHeight: 280,
        overflow: 'hidden',
      }}
    >
      {/* Search */}
      {searchable && (
        <div
          style={{
            padding: 'var(--space-2)',
            borderBottom: '1px solid var(--border-primary)',
            background: 'var(--bg-secondary)',
          }}
        >
          <Input
            ref={searchInputRef}
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            placeholder="Search..."
            prefix={<Search size={14} />}
            suffix={
              searchQuery ? (
                <button
                  onClick={() => setSearchQuery('')}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    border: 'none',
                    background: 'transparent',
                    color: 'var(--text-tertiary)',
                    cursor: 'pointer',
                    padding: 0,
                    outline: 'none',
                  }}
                  tabIndex={-1}
                  aria-label="Clear search"
                  type="button"
                >
                  <X size={14} />
                </button>
              ) : undefined
            }
            aria-label="Search options"
          />
        </div>
      )}

      {/* Options */}
      <div
        style={{
          overflowY: 'auto',
          padding: 'var(--space-1) 0',
          flex: 1,
        }}
      >
        {filteredOptions.length === 0 ? (
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              padding: 'var(--space-4) var(--space-3)',
              fontSize: 'var(--text-sm)',
              color: 'var(--text-tertiary)',
            }}
          >
            No options found
          </div>
        ) : (
          filteredOptions.map((option) => {
            const isSelected = option.value === value;
            return (
              <div
                key={option.value}
                role="option"
                aria-selected={isSelected}
                onClick={() => handleSelect(option.value)}
                onMouseEnter={(e) => {
                  if (!isSelected) {
                    e.currentTarget.style.background = 'var(--bg-hover)';
                  }
                }}
                onMouseLeave={(e) => {
                  if (!isSelected) {
                    e.currentTarget.style.background = 'transparent';
                  }
                }}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  padding: 'var(--space-2) var(--space-3)',
                  fontSize: 'var(--text-sm)',
                  color: isSelected ? 'var(--brand-primary)' : 'var(--text-primary)',
                  background: isSelected ? 'var(--brand-light)' : 'transparent',
                  cursor: 'pointer',
                  transition: 'background var(--transition-fast)',
                  fontWeight: isSelected ? 'var(--font-medium)' : 'var(--font-normal)',
                }}
              >
                {option.label}
              </div>
            );
          })
        )}
      </div>
    </div>
  ) : null;

  return (
    <div
      className={cn('select', className)}
      style={containerStyle}
      ref={containerRef}
      onKeyDown={handleKeyDown}
    >
      <button
        ref={triggerRef}
        id={buttonId}
        type="button"
        onClick={handleToggle}
        disabled={disabled}
        style={triggerStyle}
        aria-haspopup="listbox"
        aria-expanded={isOpen}
        aria-labelledby={buttonId}
        aria-label={ariaLabel}
      >
        <span
          style={{
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            whiteSpace: 'nowrap',
          }}
        >
          {selectedOption ? selectedOption.label : placeholder}
        </span>
        <ChevronDown
          size={16}
          style={{
            color: 'var(--text-tertiary)',
            flexShrink: 0,
            transition: 'transform var(--transition-fast)',
            transform: isOpen ? 'rotate(180deg)' : 'rotate(0deg)',
          }}
        />
      </button>

      {/* Dropdown rendered via Portal into document.body — immune to ancestor overflow */}
      {dropdownContent && createPortal(dropdownContent, document.body)}
    </div>
  );
}
