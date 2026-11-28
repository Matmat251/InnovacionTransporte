import { CommonModule } from '@angular/common';
import { Component, inject } from '@angular/core';
import { FormsModule } from '@angular/forms';
import { PortalStateService } from '../portal-state.service';

@Component({
  selector: 'app-reports-tab',
  standalone: true,
  imports: [CommonModule, FormsModule],
  templateUrl: './reports-tab.component.html',
})
export class ReportsTabComponent {
  readonly state = inject(PortalStateService);
}
